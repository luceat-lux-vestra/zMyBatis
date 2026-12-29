package com.algorist.zMyBatis.sandbox;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.security.ProtectionDomain;
import java.time.temporal.Temporal;
import java.util.Collection;
import java.util.Date;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.ognl.ASTProperty;
import org.apache.ibatis.ognl.MethodAccessor;
import org.apache.ibatis.ognl.Node;
import org.apache.ibatis.ognl.ObjectElementsAccessor;
import org.apache.ibatis.ognl.Ognl;
import org.apache.ibatis.ognl.OgnlContext;
import org.apache.ibatis.ognl.OgnlException;
import org.apache.ibatis.ognl.OgnlRuntime;
import org.apache.ibatis.ognl.PropertyAccessor;
import org.apache.ibatis.session.Configuration;

/**
 * Defense Layer 2 runtime sandbox lockdown inside the isolated child {@code URLClassLoader}.
 *
 * <p>Hardens {@link Resources} classloader fallback, freezes shaded OGNL expression length limits,
 * denies all OGNL instance/static/array method invocations, blocks reflective/runtime classes, and
 * guards default property accessors against writes and reflective traversal.
 */
public final class OgnlSandboxGuard {
    private static final int MAX_EXPRESSION_LENGTH = 65_536;

    private static final Set<String> DENIED_PROPERTIES = Set.of(
        "class",
        "getClass",
        "classLoader",
        "declaringClass",
        "protectionDomain"
    );

    private static final Set<String> AMBIGUOUS_MAP_PSEUDO_PROPERTIES = Set.of(
        "size",
        "keys",
        "keySet",
        "values",
        "isEmpty"
    );

    private static final Class<?>[] METHOD_LOCKED_TYPES = new Class<?>[] {
        Object.class,
        Object[].class,
        boolean[].class,
        byte[].class,
        short[].class,
        char[].class,
        int[].class,
        long[].class,
        float[].class,
        double[].class
    };

    private static final Class<?>[] DENIED_PROPERTY_TYPES = new Class<?>[] {
        Class.class,
        ClassLoader.class,
        Module.class,
        Runtime.class,
        ProcessBuilder.class,
        System.class,
        Thread.class,
        Package.class,
        Member.class,
        ProtectionDomain.class
    };

    private static volatile boolean installed = false;

    private OgnlSandboxGuard() {}

    /**
     * Installs runtime isolation and OGNL guards once per sandbox classloader.
     *
     * @throws IllegalStateException if the agent or MyBatis classes are not isolated in
     *     {@code sandboxLoader} or if {@link Resources} classloader pinning cannot be verified.
     */
    public static synchronized void install(ClassLoader sandboxLoader) {
        if (sandboxLoader == null) {
            throw new IllegalStateException("mybatis-sandbox-loader-missing");
        }
        if (OgnlSandboxGuard.class.getClassLoader() != sandboxLoader) {
            throw new IllegalStateException("mybatis-sandbox-agent-not-isolated");
        }
        if (Configuration.class.getClassLoader() != sandboxLoader) {
            throw new IllegalStateException("mybatis-configuration-not-isolated");
        }
        if (Ognl.class.getClassLoader() != sandboxLoader) {
            throw new IllegalStateException("mybatis-ognl-runtime-not-isolated");
        }
        if (Resources.class.getClassLoader() != sandboxLoader) {
            throw new IllegalStateException("mybatis-resources-not-isolated");
        }
        if (installed) {
            return;
        }

        hardenResources(sandboxLoader);

        Ognl.applyExpressionMaxLength(MAX_EXPRESSION_LENGTH);
        Ognl.freezeExpressionMaxLength();

        Class<?> contextMapClass = initializeDynamicContextFirst(sandboxLoader);
        installMethodAccessorLockdown();
        installPropertyAccessorLockdown(contextMapClass);

        installed = true;
    }

    private static void hardenResources(ClassLoader sandboxLoader) {
        Resources.setDefaultClassLoader(sandboxLoader);
        if (Resources.getDefaultClassLoader() != sandboxLoader) {
            throw new IllegalStateException("mybatis-resources-default-loader-mismatch");
        }
        try {
            Field wrapperField = Resources.class.getDeclaredField("classLoaderWrapper");
            if (!wrapperField.trySetAccessible()) {
                throw new IllegalStateException("mybatis-resources-wrapper-inaccessible");
            }
            Object wrapper = wrapperField.get(null);
            if (wrapper == null || wrapper.getClass().getClassLoader() != sandboxLoader) {
                throw new IllegalStateException("mybatis-resources-wrapper-not-isolated");
            }
            Field systemLoaderField = wrapper.getClass().getDeclaredField("systemClassLoader");
            if (!systemLoaderField.trySetAccessible()) {
                throw new IllegalStateException("mybatis-resources-system-loader-inaccessible");
            }
            systemLoaderField.set(wrapper, sandboxLoader);
            if (systemLoaderField.get(wrapper) != sandboxLoader) {
                throw new IllegalStateException("mybatis-resources-system-loader-mismatch");
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("mybatis-resources-hardening-failed", e);
        }
    }

    private static Class<?> initializeDynamicContextFirst(ClassLoader sandboxLoader) {
        try {
            Class<?> dynamicContextClass = Class.forName(
                "org.apache.ibatis.scripting.xmltags.DynamicContext",
                true,
                sandboxLoader
            );
            Class<?> contextMapClass = Class.forName(
                "org.apache.ibatis.scripting.xmltags.DynamicContext$ContextMap",
                true,
                sandboxLoader
            );
            if (dynamicContextClass.getClassLoader() != sandboxLoader
                    || contextMapClass.getClassLoader() != sandboxLoader) {
                throw new IllegalStateException("mybatis-dynamic-context-not-isolated");
            }
            return contextMapClass;
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("mybatis-dynamic-context-unavailable", e);
        }
    }

    private static void installMethodAccessorLockdown() {
        MethodAccessor denyAllMethods = new MethodAccessor() {
            @Override
            public Object callStaticMethod(
                    OgnlContext context,
                    Class<?> targetClass,
                    String methodName,
                    Object[] args) {
                throw new SecurityException("OGNL static method invocation denied");
            }

            @Override
            public Object callMethod(
                    OgnlContext context,
                    Object target,
                    String methodName,
                    Object[] args) {
                throw new SecurityException("OGNL instance method invocation denied");
            }
        };

        for (Class<?> type : METHOD_LOCKED_TYPES) {
            OgnlRuntime.setMethodAccessor(type, denyAllMethods);
        }
    }

    private static void installPropertyAccessorLockdown(Class<?> contextMapClass) {
        PropertyAccessor denyAllProperties = new PropertyAccessor() {
            @Override
            public Object getProperty(OgnlContext context, Object target, Object name) {
                throw new SecurityException("OGNL reflective property access denied");
            }

            @Override
            public void setProperty(OgnlContext context, Object target, Object name, Object value) {
                throw new SecurityException("OGNL property mutation denied");
            }

            @Override
            public String getSourceAccessor(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }

            @Override
            public String getSourceSetter(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }
        };

        for (Class<?> denied : DENIED_PROPERTY_TYPES) {
            OgnlRuntime.setPropertyAccessor(denied, denyAllProperties);
        }

        Class<?>[] wrappedTypes = new Class<?>[] {
            Object.class,
            Object[].class,
            boolean[].class,
            byte[].class,
            short[].class,
            char[].class,
            int[].class,
            long[].class,
            float[].class,
            double[].class,
            List.class,
            Map.class,
            Set.class,
            Iterator.class,
            Enumeration.class,
            contextMapClass
        };

        for (Class<?> type : wrappedTypes) {
            try {
                PropertyAccessor existing = OgnlRuntime.getPropertyAccessor(type);
                OgnlRuntime.setPropertyAccessor(
                    type,
                    new GuardedPropertyAccessor(existing, type == Object.class)
                );
            } catch (OgnlException e) {
                throw new IllegalStateException("mybatis-ognl-property-accessor-unavailable", e);
            }
        }

        // Top-level DTO objects use field-lookup semantics rather than Map pseudo-properties.
        // Nested untyped objects inside a DTO fail closed on non-indexed dot access to the five
        // Map pseudo-property names (matching OGNL MapPropertyAccessor's indexedAccess rule) so
        // explicit indexed lookups like filters['size'] continue to read the stored key.
        PropertyAccessor dtoAccessor = new PropertyAccessor() {
            @Override
            public Object getProperty(OgnlContext context, Object target, Object name) {
                SandboxDtoMap dto = (SandboxDtoMap) target;
                if (dto.isAmbiguousNested()
                        && name instanceof String propertyName
                        && !isIndexedPropertyAccess(context)
                        && AMBIGUOUS_MAP_PSEUDO_PROPERTIES.contains(propertyName)) {
                    throw new SecurityException(
                        "OGNL ambiguous nested DTO/Map pseudo-property access denied: " + propertyName
                    );
                }
                return dto.get(name);
            }

            @Override
            public void setProperty(OgnlContext context, Object target, Object name, Object value) {
                throw new SecurityException("OGNL property mutation denied");
            }

            @Override
            public String getSourceAccessor(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }

            @Override
            public String getSourceSetter(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }
        };
        OgnlRuntime.setPropertyAccessor(
            SandboxDtoMap.class,
            new GuardedPropertyAccessor(dtoAccessor, false)
        );

        // OGNL membership enumerates elements independently of property access.
        // A DTO is one object, even though the sandbox stores its fields in a map.
        ObjectElementsAccessor objectElements = new ObjectElementsAccessor();
        OgnlRuntime.setElementsAccessor(SandboxDtoMap.class, target -> {
            if (((SandboxDtoMap) target).isAmbiguousNested()) {
                throw new SandboxDtoMap.DtoEnumerationUnsupportedException();
            }
            return objectElements.getElements(target);
        });

        PropertyAccessor enumAccessor = new PropertyAccessor() {
            @Override
            public Object getProperty(OgnlContext context, Object target, Object name) {
                SandboxEnumValue enumValue = (SandboxEnumValue) target;
                if ("name".equals(name)) {
                    if (enumValue.definesNamePropertyGetter()) {
                        throw new SecurityException(
                            "OGNL enum custom name property getter unsupported"
                        );
                    }
                    return enumValue.constantName();
                }
                if ("ordinal".equals(name)) {
                    if (enumValue.definesOrdinalPropertyGetter()) {
                        throw new SecurityException(
                            "OGNL enum custom ordinal property getter unsupported"
                        );
                    }
                    return enumValue.ordinal();
                }
                throw new SecurityException("OGNL enum property access denied: " + name);
            }

            @Override
            public void setProperty(OgnlContext context, Object target, Object name, Object value) {
                throw new SecurityException("OGNL property mutation denied");
            }

            @Override
            public String getSourceAccessor(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }

            @Override
            public String getSourceSetter(OgnlContext context, Object target, Object index) {
                throw new SecurityException("OGNL bytecode compilation denied");
            }
        };
        OgnlRuntime.setPropertyAccessor(
            SandboxEnumValue.class,
            new GuardedPropertyAccessor(enumAccessor, false)
        );
    }

    private static boolean isIndexedPropertyAccess(OgnlContext context) {
        if (context == null) {
            return false;
        }
        Node current = context.getCurrentNode();
        if (current == null) {
            return false;
        }
        Node node = current.jjtGetParent();
        if (node != null && !(node instanceof ASTProperty)) {
            node = node.jjtGetParent();
        }
        return node instanceof ASTProperty property && property.isIndexedAccess();
    }

    private static boolean isAllowedObjectTarget(Object target) {
        return target == null
            || isAllowedContainerTarget(target)
            || isAllowedScalarTarget(target);
    }

    private static boolean isAllowedContainerTarget(Object target) {
        return target.getClass().isArray()
            || target instanceof Map<?, ?>
            || target instanceof Collection<?>
            || target instanceof Iterator<?>
            || target instanceof Enumeration<?>;
    }

    private static boolean isAllowedScalarTarget(Object target) {
        return target instanceof CharSequence
            || target instanceof Number
            || target instanceof Boolean
            || target instanceof Character
            || target instanceof Enum<?>
            || target instanceof SandboxEnumValue
            || target instanceof Temporal
            || target instanceof Date
            || target instanceof UUID;
    }

    private static boolean isDeniedReflectiveResult(Object result) {
        return result instanceof Class<?>
            || result instanceof ClassLoader
            || result instanceof ProtectionDomain
            || result instanceof Member
            || result instanceof Runtime
            || result instanceof Module
            || result instanceof ProcessBuilder
            || result instanceof Thread
            || result instanceof Package;
    }

    private static final class GuardedPropertyAccessor implements PropertyAccessor {
        private final PropertyAccessor delegate;
        private final boolean enforceAllowedTarget;

        GuardedPropertyAccessor(PropertyAccessor delegate, boolean enforceAllowedTarget) {
            this.delegate = delegate;
            this.enforceAllowedTarget = enforceAllowedTarget;
        }

        @Override
        public Object getProperty(OgnlContext context, Object target, Object name) throws OgnlException {
            if (name != null && DENIED_PROPERTIES.contains(String.valueOf(name))) {
                throw new SecurityException("OGNL reflective property denied");
            }
            if (enforceAllowedTarget && !isAllowedObjectTarget(target)) {
                throw new SecurityException("OGNL property access denied on target type");
            }
            Object result = delegate.getProperty(context, target, name);
            if (isDeniedReflectiveResult(result)) {
                throw new SecurityException("OGNL reflective result denied");
            }
            return result;
        }

        @Override
        public void setProperty(OgnlContext context, Object target, Object name, Object value) {
            throw new SecurityException("OGNL property mutation denied");
        }

        @Override
        public String getSourceAccessor(OgnlContext context, Object target, Object index) {
            throw new SecurityException("OGNL bytecode compilation denied");
        }

        @Override
        public String getSourceSetter(OgnlContext context, Object target, Object index) {
            throw new SecurityException("OGNL bytecode compilation denied");
        }
    }
}
