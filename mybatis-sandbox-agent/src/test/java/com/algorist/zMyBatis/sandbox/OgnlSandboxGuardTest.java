package com.algorist.zMyBatis.sandbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.apache.ibatis.session.Configuration;
import org.junit.Test;

public class OgnlSandboxGuardTest {

    @Test
    public void installRejectsNullOrNonMatchingClassLoader() {
        try {
            OgnlSandboxGuard.install(null);
            fail("Expected IllegalStateException for null loader");
        } catch (IllegalStateException expected) {
            assertEquals("mybatis-sandbox-loader-missing", expected.getMessage());
        }

        try {
            OgnlSandboxGuard.install(ClassLoader.getPlatformClassLoader());
            fail("Expected IllegalStateException for mismatched loader");
        } catch (IllegalStateException expected) {
            assertEquals("mybatis-sandbox-agent-not-isolated", expected.getMessage());
        }
    }

    @Test
    public void resourcesAndExpressionMaxLengthAreHardenedInsideSandbox() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Class<?> resourcesClass = Class.forName("org.apache.ibatis.io.Resources", true, loader);
            assertSame(loader, resourcesClass.getClassLoader());
            assertSame(loader, resourcesClass.getMethod("getDefaultClassLoader").invoke(null));

            Field wrapperField = resourcesClass.getDeclaredField("classLoaderWrapper");
            wrapperField.setAccessible(true);
            Object wrapper = wrapperField.get(null);
            Field systemLoaderField = wrapper.getClass().getDeclaredField("systemClassLoader");
            systemLoaderField.setAccessible(true);
            assertSame(loader, systemLoaderField.get(wrapper));

            // Unloaded host classpath canary must neither resolve nor run <clinit> through
            // hardened Resources.classForName when the sandbox TCCL is active.
            assertFalse("Canary <clinit> must not have run before probe", SandboxCanaryObserver.CLINIT_RAN);
            Thread thread = Thread.currentThread();
            ClassLoader previousTccl = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            try {
                resourcesClass
                    .getMethod("classForName", String.class)
                    .invoke(null, "com.algorist.zMyBatis.sandbox.SandboxHostCanary");
                fail("Hardened Resources must not load host classpath classes");
            } catch (InvocationTargetException expected) {
                assertTrue(
                    "Expected ClassNotFoundException but got: " + expected.getTargetException(),
                    expected.getTargetException() instanceof ClassNotFoundException
                );
            } finally {
                thread.setContextClassLoader(previousTccl);
            }
            assertFalse("Canary <clinit> must never execute via sandbox Resources", SandboxCanaryObserver.CLINIT_RAN);

            // Ognl expression max length is frozen and cannot be mutated.
            Class<?> ognlClass = Class.forName("org.apache.ibatis.ognl.Ognl", true, loader);
            try {
                ognlClass.getMethod("applyExpressionMaxLength", Integer.class).invoke(null, 100_000);
                fail("Expected frozen expressionMaxLength to reject mutation");
            } catch (InvocationTargetException expected) {
                assertTrue(
                    "Expected IllegalStateException but got: " + expected.getTargetException(),
                    expected.getTargetException() instanceof IllegalStateException
                );
            }
        }
    }

    @Test
    public void staticAndInstanceMethodsIncludingAllPrimitiveArraysAreDenied() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("text", "  hello  ");
            root.put("list", new ArrayList<>(List.of("a", "b")));
            root.put("map", new LinkedHashMap<>(Map.of("k", "v")));
            root.put("objArr", new String[] {"a", "b"});
            root.put("boolArr", new boolean[] {true, false});
            root.put("byteArr", new byte[] {1, 2});
            root.put("shortArr", new short[] {1, 2});
            root.put("charArr", new char[] {'a', 'b'});
            root.put("intArr", new int[] {1, 2});
            root.put("longArr", new long[] {1L, 2L});
            root.put("floatArr", new float[] {1.0f, 2.0f});
            root.put("doubleArr", new double[] {1.0d, 2.0d});

            List<String> deniedExpressions = List.of(
                "@java.lang.Runtime@getRuntime()",
                "@java.lang.System@getProperty('user.home')",
                "text.trim()",
                "text.toString()",
                "list.add('evil')",
                "map.put('a', 'b')",
                "objArr.clone()",
                "objArr.toString()",
                "boolArr.clone()",
                "byteArr.clone()",
                "shortArr.clone()",
                "charArr.clone()",
                "intArr.clone()",
                "longArr.clone()",
                "floatArr.clone()",
                "doubleArr.clone()",
                "intArr.hashCode()",
                "byteArr.getClass()"
            );

            for (String expr : deniedExpressions) {
                assertOgnlSecurityDenied(loader, expr, root);
            }

            // Interface static methods (e.g., List.of / Map.of) have no superclass Object handler
            // in shaded OGNL and must also fail closed without executing.
            for (String ifaceExpr : List.of("@java.util.List@of('a')", "@java.util.Map@of('k', 'v')")) {
                try {
                    evalOgnl(loader, ifaceExpr, root);
                    fail("Expected interface static call to fail closed: " + ifaceExpr);
                } catch (InvocationTargetException expected) {
                    Throwable target = expected.getTargetException();
                    assertNotNull(target);
                    assertTrue(
                        "Expected OgnlException or SecurityException for " + ifaceExpr + ", got: " + target,
                        target instanceof SecurityException
                            || target.getClass().getName().startsWith("org.apache.ibatis.ognl.")
                    );
                }
            }
        }
    }

    @Test
    public void reflectivePropertiesDeniedTargetsAndMutationsAreBlocked() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("text", "abc");
            root.put("intArr", new int[] {7, 8});
            root.put("cls", String.class);
            root.put("cl", ClassLoader.getPlatformClassLoader());
            root.put("rt", Runtime.getRuntime());
            root.put("thread", Thread.currentThread());
            root.put("file", new File("tmp"));
            root.put("map", new LinkedHashMap<>(Map.of("k", "v")));

            List<String> deniedExpressions = List.of(
                "text.class",
                "text['class']",
                "text.classLoader",
                "text.declaringClass",
                "text.protectionDomain",
                "intArr.class",
                "cls.name",
                "cl.parent",
                "rt.availableProcessors",
                "thread.name",
                "file.path",
                "map.k = 'mutated'",
                "k = 'mutated'"
            );

            for (String expr : deniedExpressions) {
                assertOgnlSecurityDenied(loader, expr, root);
            }

            // Direct Ognl.setValue must also be blocked.
            Class<?> ognlClass = Class.forName("org.apache.ibatis.ognl.Ognl", true, loader);
            Method setValue = ognlClass.getMethod("setValue", String.class, Object.class, Object.class);
            try {
                setValue.invoke(null, "k", root.get("map"), "mutated");
                fail("Expected SecurityException for Ognl.setValue");
            } catch (InvocationTargetException expected) {
                assertSecurityExceptionInChain("Ognl.setValue", expected);
            }
        }
    }

    @Test
    public void legitimateReadOnlyPropertyAndArrayLengthAccessRemainsAllowed() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("name", "alice");
            root.put("count", 3);
            root.put("items", List.of("x", "y"));
            root.put("intArr", new int[] {10, 20});
            root.put("strArr", new String[] {"p", "q"});
            root.put("nested", Map.of("active", true));

            assertEquals("alice", evalOgnl(loader, "name", root));
            assertEquals(Boolean.TRUE, evalOgnl(loader, "name != null and count > 0", root));
            assertEquals(2, evalOgnl(loader, "items.size", root));
            assertEquals("x", evalOgnl(loader, "items[0]", root));
            assertEquals(2, evalOgnl(loader, "intArr.length", root));
            assertEquals(20, evalOgnl(loader, "intArr[1]", root));
            assertEquals(2, evalOgnl(loader, "strArr.length", root));
            assertEquals("q", evalOgnl(loader, "strArr[1]", root));
            assertEquals(Boolean.TRUE, evalOgnl(loader, "nested.active", root));
        }
    }

    @Test
    public void sandboxParameterBuilderInstantiatesParamMapStrictlyInsideChildLoader() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Class<?> builderClass = Class.forName(
                "com.algorist.zMyBatis.sandbox.SandboxParameterBuilder",
                true,
                loader
            );
            Method build = builderClass.getDeclaredMethod("build", String.class, Object.class, String.class);
            build.setAccessible(true);

            Map<String, Object> multi = new LinkedHashMap<>();
            multi.put("id", 42L);
            multi.put("param1", 42L);
            Object built = build.invoke(null, "MULTI", multi, null);
            Method parameterObjectMethod = built.getClass().getDeclaredMethod("parameterObject");
            parameterObjectMethod.setAccessible(true);
            Method parameterTypeMethod = built.getClass().getDeclaredMethod("parameterType");
            parameterTypeMethod.setAccessible(true);
            Object paramObject = parameterObjectMethod.invoke(built);
            Class<?> paramType = (Class<?>) parameterTypeMethod.invoke(built);

            assertNotNull(paramObject);
            assertSame(loader, paramObject.getClass().getClassLoader());
            assertSame(loader, paramType.getClassLoader());
            assertEquals("org.apache.ibatis.binding.MapperMethod$ParamMap", paramObject.getClass().getName());

            // Custom Map subclass must be rejected.
            Map<String, Object> customMap = new LinkedHashMap<>() {};
            customMap.put("id", 1L);
            try {
                build.invoke(null, "MULTI", customMap, null);
                fail("Expected custom Map subclass to be rejected");
            } catch (InvocationTargetException expected) {
                assertTrue(expected.getTargetException() instanceof IllegalArgumentException);
            }
        }
    }

    @Test
    public void sandboxAgentPreparesScriptAndXmlEndToEndInsideIsolatedLoader() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            Class<?> agentClass = Class.forName(
                "com.algorist.zMyBatis.sandbox.MyBatisSandboxAgent",
                true,
                loader
            );
            Method prepareScript = agentClass.getMethod(
                "prepareScript",
                String.class,
                String.class,
                Object.class,
                String.class,
                String.class,
                Map.class
            );

            Map<String, Object> params = new LinkedHashMap<>();
            params.put("ids", List.of(10L, 20L));
            params.put("param1", List.of(10L, 20L));

            @SuppressWarnings("unchecked")
            Map<String, Object> response = (Map<String, Object>) prepareScript.invoke(
                null,
                "<script>SELECT id FROM users WHERE id IN <foreach collection=\"ids\" item=\"item\" open=\"(\" separator=\",\" close=\")\">#{item}</foreach></script>",
                "MULTI",
                params,
                null,
                null,
                Map.of("item", "FOREACH_ITEM")
            );

            assertEquals("READY", response.get("status"));
            assertEquals("SELECT id FROM users WHERE id IN ( ? , ? )", normalize((String) response.get("sql")));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> mappings = (List<Map<String, Object>>) response.get("mappings");
            assertEquals(2, mappings.size());
            assertEquals(10L, mappings.get(0).get("value"));
            assertEquals(20L, mappings.get(1).get("value"));
            assertFalse(mappings.get(0).get("foreachLocalRoot") == null);
        }
    }

    @Test
    public void snapshotMappingsPropagatesCancellationAndFatalErrorsWhileRecordingOrdinaryFailures() throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            installGuard(loader);

            Class<?> configClass = Class.forName("org.apache.ibatis.session.Configuration", true, loader);
            Object config = configClass.getDeclaredConstructor().newInstance();
            Class<?> builderClass = Class.forName("org.apache.ibatis.mapping.ParameterMapping$Builder", true, loader);
            Object builder = builderClass
                .getConstructor(configClass, String.class, Class.class)
                .newInstance(config, "id", Long.class);
            Object mapping = builderClass.getMethod("build").invoke(builder);
            List<?> mappings = List.of(mapping);

            Class<?> boundSqlClass = Class.forName("org.apache.ibatis.mapping.BoundSql", true, loader);
            Class<?> agentClass = Class.forName("com.algorist.zMyBatis.sandbox.MyBatisSandboxAgent", true, loader);
            Method snapshotMappings = agentClass.getDeclaredMethod(
                "snapshotMappings",
                ClassLoader.class,
                configClass,
                boundSqlClass,
                Object.class,
                List.class,
                Map.class
            );
            snapshotMappings.setAccessible(true);

            List<Throwable> cases = List.of(
                new AssertionError("fatal lookup"),
                new LinkageError("linkage lookup"),
                new StackOverflowError("overflow lookup"),
                new CancellationException("cancelled lookup"),
                new IllegalStateException("ordinary lookup")
            );
            for (Throwable failure : cases) {
                Map<String, Object> throwingMap = new LinkedHashMap<>() {
                    @Override
                    public Object get(Object key) {
                        if (failure instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw (Error) failure;
                    }
                };
                Object boundSql = boundSqlClass
                    .getConstructor(configClass, String.class, List.class, Object.class)
                    .newInstance(config, "SELECT ?", mappings, throwingMap);

                if (failure instanceof IllegalStateException && !(failure instanceof CancellationException)) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> result = (List<Map<String, Object>>) snapshotMappings.invoke(
                        null,
                        loader,
                        config,
                        boundSql,
                        throwingMap,
                        mappings,
                        Map.of()
                    );
                    assertEquals(1, result.size());
                    assertEquals(Boolean.FALSE, result.get(0).get("valueReady"));
                } else {
                    try {
                        snapshotMappings.invoke(
                            null,
                            loader,
                            config,
                            boundSql,
                            throwingMap,
                            mappings,
                            Map.of()
                        );
                        fail("Expected propagation for: " + failure);
                    } catch (InvocationTargetException expected) {
                        assertSame(failure, expected.getTargetException());
                    }
                }
            }
        }
    }

    private static URLClassLoader createSandboxLoader() {
        URL mybatisUrl = Configuration.class.getProtectionDomain().getCodeSource().getLocation();
        URL agentUrl = SandboxAgentAnchor.class.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull("MyBatis code source must exist", mybatisUrl);
        assertNotNull("Sandbox agent code source must exist", agentUrl);
        return new URLClassLoader(new URL[] {mybatisUrl, agentUrl}, ClassLoader.getPlatformClassLoader());
    }

    private static void installGuard(URLClassLoader loader) throws Exception {
        Class<?> guardClass = Class.forName("com.algorist.zMyBatis.sandbox.OgnlSandboxGuard", true, loader);
        assertSame(loader, guardClass.getClassLoader());
        guardClass.getMethod("install", ClassLoader.class).invoke(null, loader);
    }

    private static Object evalOgnl(URLClassLoader loader, String expression, Object root) throws Exception {
        Class<?> ognlClass = Class.forName("org.apache.ibatis.ognl.Ognl", true, loader);
        Method getValue = ognlClass.getMethod("getValue", String.class, Object.class);
        return getValue.invoke(null, expression, root);
    }

    private static void assertOgnlSecurityDenied(URLClassLoader loader, String expression, Object root) {
        try {
            evalOgnl(loader, expression, root);
            fail("Expected SecurityException for expression: " + expression);
        } catch (Throwable failure) {
            assertSecurityExceptionInChain(expression, failure);
        }
    }

    private static void assertSecurityExceptionInChain(String context, Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            if (current instanceof SecurityException) {
                return;
            }
            if (current instanceof InvocationTargetException ite) {
                current = ite.getTargetException();
            } else {
                current = current.getCause();
            }
        }
        fail("Expected SecurityException in chain for [" + context + "], got: " + failure);
    }

    private static String normalize(String sql) {
        return sql.trim().replaceAll("\\s+", " ");
    }
}
