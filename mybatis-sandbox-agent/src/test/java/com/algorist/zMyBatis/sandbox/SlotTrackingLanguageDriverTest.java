package com.algorist.zMyBatis.sandbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.junit.Test;

/**
 * PoC #2 verification suite: proves {@link SlotTrackingLanguageDriver} and
 * {@link SlotTrackingXmlScriptBuilder} achieve byte-exact SQL parity with stock MyBatis 3.6.0
 * across nested {@code <foreach>}, {@code <trim>}/{@code <where>}/{@code <set>}, {@code <bind>},
 * {@code <choose>}, {@code <include>}, static {@code RawSqlSource}, and bare dynamic
 * {@code TextSqlNode}, while accurately recording {@code bindMarkerOffsets} and runtime-observed
 * {@code ${...}} expressions with dynamic fail-closed PUA sentinel allocation.
 */
public class SlotTrackingLanguageDriverTest {
    private static final String XML_HEADER =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n"
            + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
            + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n";

    @Test
    public void nestedForeachTrimWhereSetBindChooseAndIncludeMatchStockByteForByte() throws Exception {
        String mapperXml = XML_HEADER
            + "<mapper namespace=\"demo.OrderMapper\">\n"
            + "  <sql id=\"cols\">o.id, o.status, o.payload</sql>\n"
            + "  <select id=\"search\">\n"
            + "    SELECT <include refid=\"cols\"/> FROM orders o\n"
            + "    <bind name=\"pattern\" value=\"'%' + prefix + '%'\"/>\n"
            + "    <where>\n"
            + "      <if test=\"groups != null\">\n"
            + "        AND (\n"
            + "        <foreach collection=\"groups\" item=\"grp\" separator=\" OR \">\n"
            + "          o.group_id IN\n"
            + "          <foreach collection=\"grp\" item=\"gid\" open=\"(\" separator=\",\" close=\")\">\n"
            + "            #{gid}\n"
            + "          </foreach>\n"
            + "        </foreach>\n"
            + "        )\n"
            + "      </if>\n"
            + "      <choose>\n"
            + "        <when test=\"usePattern\">\n"
            + "          AND o.code LIKE #{pattern}\n"
            + "        </when>\n"
            + "        <otherwise>\n"
            + "          AND o.code = #{fallback}\n"
            + "        </otherwise>\n"
            + "      </choose>\n"
            + "      AND o.payload ? 'flag' AND o.path = 'C:\\' AND o.owner_id = #{ownerId}\n"
            + "    </where>\n"
            + "  </select>\n"
            + "</mapper>\n";

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prefix", "ORD");
        params.put("groups", List.of(List.of(10, 20), List.of(30)));
        params.put("usePattern", Boolean.TRUE);
        params.put("fallback", "NONE");
        params.put("ownerId", 99L);

        // Stock MyBatis 3.6.0 oracle
        BoundSql stock = stockXmlBoundSql(mapperXml, "demo.OrderMapper.search", params);

        // Isolated sandbox agent with SlotTrackingLanguageDriver
        Map<String, Object> result = invokeSandboxXml(
            List.of("demo/OrderMapper.xml"),
            List.of(mapperXml),
            "demo/OrderMapper.xml",
            "demo.OrderMapper.search",
            "SELECT",
            "MULTI",
            params,
            null
        );

        assertEquals("READY", result.get("status"));
        assertEquals(XMLLanguageDriver.class.getName(), result.get("languageDriverIdentity"));
        String trackedSql = (String) result.get("sql");
        assertEquals(stock.getSql(), trackedSql);

        int[] offsets = (int[]) result.get("bindMarkerOffsets");
        assertNotNull(offsets);
        // 3 foreach ids + 1 bound pattern + 1 ownerId = 5 bindings (JSONB '?' must NOT be counted!)
        assertEquals(5, stock.getParameterMappings().size());
        assertEquals(5, offsets.length);
        for (int offset : offsets) {
            assertEquals('?', trackedSql.charAt(offset));
        }
        int jsonbQuestionMark = trackedSql.indexOf("o.payload ? 'flag'") + "o.payload ".length();
        for (int offset : offsets) {
            assertFalse("JSONB '?' must not appear in bindMarkerOffsets", offset == jsonbQuestionMark);
        }

        @SuppressWarnings("unchecked")
        List<String> observedRaw = (List<String>) result.get("observedRawExpressions");
        assertTrue(observedRaw.isEmpty());
    }

    @Test
    public void setTagStripsTrailingCommaWithoutCorruptingSlotOffsets() throws Exception {
        String mapperXml = XML_HEADER
            + "<mapper namespace=\"demo.UserMapper\">\n"
            + "  <update id=\"updateUser\">\n"
            + "    UPDATE users\n"
            + "    <set>\n"
            + "      <if test=\"name != null\">name = #{name},</if>\n"
            + "      <if test=\"email != null\">email = #{email},</if>\n"
            + "    </set>\n"
            + "    WHERE id = #{id}\n"
            + "  </update>\n"
            + "</mapper>\n";

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "Alice");
        params.put("email", "alice@example.com");
        params.put("id", 7L);

        BoundSql stock = stockXmlBoundSql(mapperXml, "demo.UserMapper.updateUser", params);
        Map<String, Object> result = invokeSandboxXml(
            List.of("demo/UserMapper.xml"),
            List.of(mapperXml),
            "demo/UserMapper.xml",
            "demo.UserMapper.updateUser",
            "UPDATE",
            "MULTI",
            params,
            null
        );

        assertEquals("READY", result.get("status"));
        String trackedSql = (String) result.get("sql");
        assertEquals(stock.getSql(), trackedSql);
        int[] offsets = (int[]) result.get("bindMarkerOffsets");
        assertEquals(3, offsets.length);
        for (int offset : offsets) {
            assertEquals('?', trackedSql.charAt(offset));
        }
    }

    @Test
    public void staticRawSqlSourceXmlAndJavaScriptTrackExactOffsets() throws Exception {
        String staticXml = XML_HEADER
            + "<mapper namespace=\"demo.StaticMapper\">\n"
            + "  <select id=\"find\">SELECT data ? 'k', #{a}, #{b} FROM items WHERE id = #{c}</select>\n"
            + "</mapper>\n";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("a", 1);
        params.put("b", 2);
        params.put("c", 3);

        BoundSql stockXml = stockXmlBoundSql(staticXml, "demo.StaticMapper.find", params);
        Map<String, Object> xmlResult = invokeSandboxXml(
            List.of("demo/StaticMapper.xml"),
            List.of(staticXml),
            "demo/StaticMapper.xml",
            "demo.StaticMapper.find",
            "SELECT",
            "MULTI",
            params,
            null
        );
        assertEquals("READY", xmlResult.get("status"));
        assertEquals(stockXml.getSql(), xmlResult.get("sql"));
        int[] xmlOffsets = (int[]) xmlResult.get("bindMarkerOffsets");
        assertEquals(3, xmlOffsets.length);
        String xmlSql = (String) xmlResult.get("sql");
        assertEquals(xmlSql.indexOf("?, ?"), xmlOffsets[0]);
        assertEquals(xmlSql.indexOf("?, ?") + 3, xmlOffsets[1]);
        assertEquals(xmlSql.lastIndexOf('?'), xmlOffsets[2]);

        // Static Java annotation script (non-<script>)
        String script = "SELECT data ? 'k', #{a}, #{b} FROM items WHERE id = #{c}";
        BoundSql stockScript = stockScriptBoundSql(script, params);
        Map<String, Object> scriptResult = invokeSandboxScript(script, "MULTI", params, null);
        assertEquals("READY", scriptResult.get("status"));
        assertEquals(stockScript.getSql(), scriptResult.get("sql"));
        assertArrayEquals(xmlOffsets, (int[]) scriptResult.get("bindMarkerOffsets"));
    }

    @Test
    public void dynamicPuaSentinelAvoidsSourceAndInputCollisionsAndFailsClosedWhenExhausted() throws Exception {
        String sourceWithFixedPua = "SELECT '\uE000\uE001', #{a}, #{b} FROM t WHERE tag = ${rawTag}";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("a", "\uE000\uE001");
        params.put("b", 42);
        params.put("rawTag", "'\uE002\uE003'");

        BoundSql stock = stockScriptBoundSql(sourceWithFixedPua, params);
        Map<String, Object> result = invokeSandboxScript(sourceWithFixedPua, "MULTI", params, null);

        assertEquals("READY", result.get("status"));
        String trackedSql = (String) result.get("sql");
        assertEquals(stock.getSql(), trackedSql);
        assertTrue(trackedSql.contains("\uE000\uE001"));
        assertTrue(trackedSql.contains("\uE002\uE003"));
        int[] offsets = (int[]) result.get("bindMarkerOffsets");
        assertEquals(2, offsets.length);
        for (int offset : offsets) {
            assertEquals('?', trackedSql.charAt(offset));
        }

        // Exhaust every PUA character U+E000..U+F8FF -> must fail closed!
        StringBuilder allPua = new StringBuilder(6400);
        for (int c = 0xE000; c <= 0xF8FF; c++) {
            allPua.append((char) c);
        }
        Map<String, Object> exhausted = invokeSandboxScript(
            "SELECT '" + allPua + "', #{id}",
            "SINGLE",
            1L,
            "java.lang.Long"
        );
        assertEquals("FAILED", exhausted.get("status"));
        assertEquals("INVARIANT", exhausted.get("failureStage"));
        assertEquals("mybatis-slot-tracking-sentinel-exhausted", exhausted.get("diagnosticType"));
    }

    @Test
    public void runtimeRawExpressionsRecordParameterlessAndNestedInsideBoundPlaceholder() throws Exception {
        // 1. Parameterless ${'1'}
        Map<String, Object> parameterless = invokeSandboxScript(
            "SELECT ${'1'}, #{id}",
            "SINGLE",
            10L,
            "java.lang.Long"
        );
        assertEquals("READY", parameterless.get("status"));
        assertEquals("SELECT 1, ?", parameterless.get("sql"));
        assertArrayEquals(new int[] {10}, (int[]) parameterless.get("bindMarkerOffsets"));
        assertEquals(List.of("'1'"), parameterless.get("observedRawExpressions"));

        // 2. #{${field}} records raw expression AND tracks resolved bind slot
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("field", "userId");
        params.put("userId", 55L);
        Map<String, Object> nested = invokeSandboxScript(
            "SELECT * FROM users WHERE id = #{${field}}",
            "MULTI",
            params,
            null
        );
        assertEquals("READY", nested.get("status"));
        assertEquals("SELECT * FROM users WHERE id = ?", nested.get("sql"));
        assertArrayEquals(new int[] {31}, (int[]) nested.get("bindMarkerOffsets"));
        assertEquals(List.of("field"), nested.get("observedRawExpressions"));

        // 3. Inactive branch does NOT record unexecuted ${...}
        Map<String, Object> inactiveParams = new LinkedHashMap<>();
        inactiveParams.put("flag", Boolean.FALSE);
        inactiveParams.put("id", 9L);
        Map<String, Object> inactive = invokeSandboxScript(
            "<script>SELECT #{id} <if test=\"flag\">, ${'1'}</if></script>",
            "MULTI",
            inactiveParams,
            null
        );
        assertEquals("READY", inactive.get("status"));
        @SuppressWarnings("unchecked")
        List<String> inactiveRaw = (List<String>) inactive.get("observedRawExpressions");
        assertTrue(inactiveRaw.isEmpty());
    }

    @Test
    public void runtimeSynthesizedSentinelCollisionFailsClosed() throws Exception {
        // Source contains only ASCII escape text '\uE000' (not the U+E000 code unit itself), so
        // the allocator picks U+E000/U+E001, and OGNL decodes the escape into U+E000 at runtime.
        // Slot tracking must detect the collision in rendered output and fail closed.
        Map<String, Object> result = invokeSandboxScript(
            "SELECT ${'\\uE000'}, #{id}",
            "SINGLE",
            1L,
            "java.lang.Long"
        );
        assertEquals("FAILED", result.get("status"));
        assertEquals("INVARIANT", result.get("failureStage"));
        assertEquals("mybatis-slot-tracking-sentinel-collision", result.get("diagnosticType"));
    }

    @Test
    public void dtoFreeContainerCachePopulatesShortCircuitsResetsAndNeverMasksDtos() throws Exception {
        SlotSentinelAllocator.SlotSentinels sentinels =
            SlotSentinelAllocator.allocate(List.of("SELECT 1"), null);
        assertNotNull(sentinels);
        SlotTrackingSession.SlotTracker tracker = new SlotTrackingSession(sentinels).newTracker();

        Object[] scalarArray = new Object[] {"a", "b"};
        List<Object> nestedSafeList = new ArrayList<>();
        nestedSafeList.add(scalarArray);
        nestedSafeList.add("c");

        // 1. Initial scan marks JDK-owned scalar containers DTO-free and records one walk.
        assertEquals(0, tracker.dtoContainerWalks());
        assertFalse(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(nestedSafeList, tracker));
        assertEquals(1, tracker.dtoContainerWalks());
        assertTrue(tracker.isKnownDtoFree(nestedSafeList));
        assertTrue(tracker.isKnownDtoFree(scalarArray));

        // 2. Repeated scans short-circuit via the cache without walking again.
        assertFalse(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(nestedSafeList, tracker));
        assertFalse(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(scalarArray, tracker));
        assertEquals(1, tracker.dtoContainerWalks());

        // 3. Sibling/parent container holding both a cached container and a SandboxDtoMap is NOT masked.
        SandboxDtoMap dto = new SandboxDtoMap(1, false);
        dto.put("id", 42);
        List<Object> dtoBearingParent = new ArrayList<>();
        dtoBearingParent.add(scalarArray);
        dtoBearingParent.add(dto);
        assertTrue(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(dtoBearingParent, tracker));
        assertEquals(2, tracker.dtoContainerWalks());
        assertFalse(tracker.isKnownDtoFree(dtoBearingParent));

        // 4. Non-JDK containers and non-JDK component arrays are never cached.
        Iterable<Object> customIterable = () -> List.<Object>of("x").iterator();
        assertFalse(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(customIterable, tracker));
        assertFalse(tracker.isKnownDtoFree(customIterable));
        SlotTrackingLanguageDriverTest[] nonJdkArray = new SlotTrackingLanguageDriverTest[0];
        assertFalse(SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(nonJdkArray, tracker));
        assertFalse(tracker.isKnownDtoFree(nonJdkArray));

        // 5. reset() clears both the cache and walk counter so subsequent scans re-walk fresh data.
        tracker.reset();
        assertEquals(0, tracker.dtoContainerWalks());
        assertFalse(tracker.isKnownDtoFree(scalarArray));
        assertFalse(tracker.isKnownDtoFree(nestedSafeList));
        scalarArray[0] = dto;
        assertTrue(
            "After reset(), rescanning must detect the DTO",
            SlotTrackingXmlScriptBuilder.containsSandboxDtoMap(scalarArray, tracker)
        );
        assertEquals(1, tracker.dtoContainerWalks());

        // 6. End-to-end sandbox check: caching safeItems inside <foreach> never masks a sibling DTO array.
        Map<String, Object> dtoPayload = new LinkedHashMap<>();
        dtoPayload.put("id", 7);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("safeItems", new Object[] {"x", "y"});
        params.put(
            "dtoItems",
            new Object[] {
                new AbstractMap.SimpleImmutableEntry<>(
                    SandboxParameterBuilder.DTO_ENVELOPE_MARKER,
                    dtoPayload
                )
            }
        );
        Map<String, Object> rejected = invokeSandboxScript(
            "<script>SELECT "
                + "<foreach collection=\"safeItems\" item=\"s\" separator=\",\">/*${safeItems}*/ #{s}</foreach>"
                + ", ${dtoItems}</script>",
            "MULTI",
            params,
            null
        );
        assertEquals("FAILED", rejected.get("status"));
        assertEquals("DTO_RAW_INTERPOLATION_UNSUPPORTED", rejected.get("failureStage"));
    }

    @Test
    public void callerMapAndDtoNeverCompareStructurallyInEitherOrder() throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("label", "one");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("dto", new AbstractMap.SimpleImmutableEntry<>(SandboxParameterBuilder.DTO_ENVELOPE_MARKER, fields));
        params.put("ordinary", new LinkedHashMap<>(fields));
        for (String comparison : List.of("ordinary == dto", "dto != ordinary")) {
            String script = "<script>SELECT 1 <if test=\"" + comparison + "\">WHERE 1 = 1</if></script>";
            Map<String, Object> result = invokeSandboxScript(script, "MULTI", params, null);
            assertEquals("FAILED", result.get("status"));
            assertEquals("DTO_EQUALITY_UNSUPPORTED", result.get("failureStage"));
        }
    }

    private record NullableDto(Long id) {}

    @Test
    public void membershipUsesObjectElementsForDtosAndValuesForGenuineMaps() throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("id", null);
        Object dto = new AbstractMap.SimpleImmutableEntry<>(SandboxParameterBuilder.DTO_ENVELOPE_MARKER, fields);
        for (String test : List.of("null not in _parameter", "null in _parameter", "_parameter in _parameter")) {
            String script = "<script>SELECT 1 <if test=\"" + test + "\">WHERE 1 = 1</if></script>";
            Map<String, Object> result = invokeSandboxScript(script, "SINGLE", dto, "java.util.Map");
            assertEquals("READY", result.get("status"));
            assertEquals(stockScriptBoundSql(script, new NullableDto(null)).getSql(), result.get("sql"));
            Map<String, Object> map = invokeSandboxScript(script, "SINGLE", fields, "java.util.Map");
            assertEquals("READY", map.get("status"));
            assertEquals(stockScriptBoundSql(script, fields).getSql(), map.get("sql"));
        }
        Object nested = new AbstractMap.SimpleImmutableEntry<>(SandboxParameterBuilder.AMBIGUOUS_DTO_ENVELOPE_MARKER, fields);
        Map<String, Object> ambiguous = invokeSandboxScript(
            "<script>SELECT 1 <if test=\"null in child\">WHERE 1 = 1</if></script>",
            "MULTI", Map.of("child", nested), null
        );
        assertEquals("FAILED", ambiguous.get("status"));
        assertEquals("DTO_ENUMERATION_UNSUPPORTED", ambiguous.get("failureStage"));
    }

    @Test
    public void foreachOverSandboxDtoMapFailsClosedWhileGenuineMapIterates() throws Exception {
        Map<String, Object> dtoPayload = new LinkedHashMap<>();
        dtoPayload.put("a", 1);
        dtoPayload.put("b", 2);
        Object dtoEnvelope = new AbstractMap.SimpleImmutableEntry<>(
            SandboxParameterBuilder.DTO_ENVELOPE_MARKER,
            dtoPayload
        );
        Map<String, Object> dtoRejected = invokeSandboxScript(
            "<script>SELECT <foreach collection=\"_parameter\" item=\"v\" separator=\",\">1</foreach></script>",
            "SINGLE",
            dtoEnvelope,
            "java.util.Map"
        );
        assertEquals("FAILED", dtoRejected.get("status"));
        assertEquals("DTO_FOREACH_ITERATION_UNSUPPORTED", dtoRejected.get("failureStage"));

        String mapScript =
            "<script>SELECT <foreach collection=\"_parameter\" item=\"v\" separator=\",\">#{v}</foreach></script>";
        BoundSql stockMap = stockScriptBoundSql(mapScript, dtoPayload);
        Map<String, Object> genuineMapResult = invokeSandboxScript(
            mapScript,
            "SINGLE",
            dtoPayload,
            "java.util.Map"
        );
        assertEquals("READY", genuineMapResult.get("status"));
        assertEquals(stockMap.getSql(), genuineMapResult.get("sql"));
    }

    @Test
    public void sharedParameterAliasIdentityPreservedAcrossMultiParamMaterialization() throws Exception {
        List<String[]> sharedRows = new ArrayList<>();
        sharedRows.add(new String[] {"x", "y"});
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("rows", sharedRows);
        params.put("param1", sharedRows);

        String script = "<script>SELECT 1 <if test=\"rows == param1\">WHERE 1 = 1</if></script>";
        BoundSql stock = stockScriptBoundSql(script, params);
        Map<String, Object> result = invokeSandboxScript(script, "MULTI", params, null);
        assertEquals("READY", result.get("status"));
        assertEquals(stock.getSql(), result.get("sql"));
        assertTrue(((String) result.get("sql")).contains("WHERE 1 = 1"));
    }

    @Test
    public void trimOverridesCannotHideBindMarkersFromStockMatching() throws Exception {
        Map<String, Object> params = Map.of("flag", true, "id", 1);
        for (String trim : List.of(
                "<trim prefixOverrides=\"AND |? OR \">#{flag} OR id = #{id}</trim>",
                "<trim suffixOverrides=\" OR ?| AND ?\">id = #{id} OR #{flag}</trim>")) {
            String script = "<script>SELECT * FROM users WHERE " + trim + "</script>";
            BoundSql stock = stockScriptBoundSql(script, params);
            assertEquals("SELECT * FROM users WHERE id = ?", stock.getSql().replaceAll("\\s+", " ").trim());
            assertEquals(2, stock.getParameterMappings().size());
            Map<String, Object> result = invokeSandboxScript(script, "MULTI", params, null);
            assertEquals("FAILED", result.get("status"));
            assertEquals("TRIM_OVERRIDE_UNSUPPORTED", result.get("failureStage"));
        }
    }

    private static final class QueryMap extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
    }

    private record SizedBean(int size) {}

    @Test
    public void stockMapSubclassAndBeanDifferForSize() {
        QueryMap map = new QueryMap();
        map.put("size", 0);
        String script = "<script>SELECT 1 <if test=\"_parameter.size == 1\">WHERE active = 1</if></script>";
        assertEquals("SELECT 1 WHERE active = 1", stockScriptBoundSql(script, map).getSql().replaceAll("\\s+", " "));
        assertEquals("SELECT 1", stockScriptBoundSql(script, new SizedBean(0)).getSql());
    }

    @Test
    public void trimLocalBindDoesNotLeakToEnclosingContextMatchingStockMyBatis360() throws Exception {
        String mapperXml = XML_HEADER
            + "<mapper namespace=\"demo.TrimScopeMapper\">\n"
            + "  <select id=\"q1\"><trim><bind name=\"col\" value=\"userId\"/></trim> SELECT ${col}</select>\n"
            + "  <select id=\"q2\"><trim><bind name=\"col\" value=\"'safe'\"/></trim> SELECT ${col}</select>\n"
            + "</mapper>\n";

        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("userId", "from_user");
        BoundSql stock1 = stockXmlBoundSql(mapperXml, "demo.TrimScopeMapper.q1", p1);
        Map<String, Object> sandbox1 = invokeSandboxXml(
            List.of("demo/TrimScopeMapper.xml"),
            List.of(mapperXml),
            "demo/TrimScopeMapper.xml",
            "demo.TrimScopeMapper.q1",
            "SELECT",
            "SINGLE",
            p1,
            "java.util.Map"
        );
        assertEquals("READY", sandbox1.get("status"));
        assertEquals("SELECT", stock1.getSql());
        assertEquals(stock1.getSql(), sandbox1.get("sql"));

        // With MULTI (MapperMethod.ParamMap), <bind name="col"> inside <trim> is NOT visible after
        // </trim>, so ${col} fails with BindingException in stock MyBatis 3.6.0 and the sandbox alike.
        boolean multiThrewBinding = false;
        try {
            invokeSandboxXml(
                List.of("demo/TrimScopeMapper.xml"),
                List.of(mapperXml),
                "demo/TrimScopeMapper.xml",
                "demo.TrimScopeMapper.q1",
                "SELECT",
                "MULTI",
                p1,
                null
            );
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause != null) {
                Class<?> bindingExceptionClass = Class.forName(
                    "org.apache.ibatis.binding.BindingException",
                    false,
                    cause.getClass().getClassLoader()
                );
                multiThrewBinding = bindingExceptionClass.isInstance(cause);
            }
        }
        assertTrue("Expected MULTI ParamMap lookup of trimmed-away bind 'col' to throw BindingException", multiThrewBinding);

        Map<String, Object> p2 = new LinkedHashMap<>();
        p2.put("col", "CALLER_COL");
        BoundSql stock2 = stockXmlBoundSql(mapperXml, "demo.TrimScopeMapper.q2", p2);
        Map<String, Object> sandbox2 = invokeSandboxXml(
            List.of("demo/TrimScopeMapper.xml"),
            List.of(mapperXml),
            "demo/TrimScopeMapper.xml",
            "demo.TrimScopeMapper.q2",
            "SELECT",
            "MULTI",
            p2,
            null
        );
        assertEquals("READY", sandbox2.get("status"));
        assertEquals("SELECT CALLER_COL", stock2.getSql());
        assertEquals(stock2.getSql(), sandbox2.get("sql"));
        // Observed raw origin for ${col} after </trim> must NOT carry the trimmed-away 'safe' bind.
        @SuppressWarnings("unchecked")
        List<List<String>> origins = (List<List<String>>) sandbox2.get("observedRawOrigins");
        assertEquals(1, origins.size());
        assertTrue(origins.get(0).isEmpty());
    }

    @Test
    public void sequentialForeachUsesStockIterationWithoutIndexedReads() {
        List<Object> elements = List.of(10, Map.entry(1, 20), 30);
        List<Object> sequential = new LinkedList<>(elements) {
            private static final long serialVersionUID = 1L;

            @Override
            public Object get(int index) {
                throw new AssertionError("Sequential lists must not be indexed during foreach");
            }
        };
        // The middle key equals its ordinal, so the rendered SQL alone cannot distinguish it.
        List<List<String>> expected = List.of(List.of("idx", "0"), List.of("idx", "rows"), List.of("idx", "2"));
        assertEquals(expected, directIndexOrigins(new ArrayList<>(elements)));
        assertEquals(expected, directIndexOrigins(sequential));
    }

    private static List<List<String>> directIndexOrigins(List<?> rows) {
        String script = """
            <script>SELECT <foreach collection="rows" index="idx" separator=",">${idx}</foreach></script>
            """.strip();
        Map<String, Object> params = Map.of("rows", rows);
        // Exercise the driver directly since inbound sandbox lists are copied into ArrayList.
        SlotTrackingSession session = new SlotTrackingSession(SlotSentinelAllocator.allocate(List.of(script), null));
        SqlSource source = new SlotTrackingLanguageDriver(session).createSqlSource(new Configuration(), script, Map.class);
        BoundSql sql = source.getBoundSql(params);
        SlotTrackingSession.ExtractionResult result = session.extract(sql.getSql(), sql.getParameterMappings().size());
        assertTrue(result.success());
        assertEquals(stockScriptBoundSql(script, params).getSql(), result.sql());
        return result.observedRawOrigins();
    }

    @Test
    public void positionalOriginsNeverReplaceNumericMapKeysOrEntryKeys() throws Exception {
        assertIndexOrigin(new int[] {7}, "0");
        assertIndexOrigin(List.of(7), "0");
        assertIndexOrigin(Map.of(0, 7), "rows");
        assertIndexOrigin(List.of(Map.entry(0, 7)), "rows");
    }

    private static void assertIndexOrigin(Object rows, String expectedOrigin) throws Exception {
        String script = """
            <script>SELECT <foreach collection="rows" index="idx" item="v" separator=",">${idx}</foreach></script>
            """.strip();
        Map<String, Object> params = Map.of("rows", rows);
        Map<String, Object> result = invokeSandboxScript(script, "MULTI", params, null);
        assertEquals("READY", result.get("status"));
        assertEquals(stockScriptBoundSql(script, params).getSql(), result.get("sql"));
        assertEquals(List.of("idx"), result.get("observedRawExpressions"));
        assertEquals(List.of(List.of("v", "rows", "idx", expectedOrigin)), result.get("observedRawOrigins"));
    }

    @Test
    public void syntheticScalarValueReassignmentIsTrackedBeforeRawOriginCapture() throws Exception {
        String mapperXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="demo.ValueOverwriteMapper">
              <select id="q">
                <bind name="value" value="'safe'"/>
                SELECT ${value}
              </select>
            </mapper>
            """;
        Map<String, Object> sandbox = invokeSandboxXml(
            List.of("demo/ValueOverwriteMapper.xml"),
            List.of(mapperXml),
            "demo/ValueOverwriteMapper.xml",
            "demo.ValueOverwriteMapper.q",
            "SELECT",
            "SINGLE",
            "CALLER_COL",
            "java.lang.String"
        );
        assertEquals("READY", sandbox.get("status"));
        assertEquals("SELECT CALLER_COL", ((String) sandbox.get("sql")).trim());
        @SuppressWarnings("unchecked")
        List<List<String>> origins = (List<List<String>>) sandbox.get("observedRawOrigins");
        assertEquals(1, origins.size());
        assertEquals(List.of("value", "'safe'", "value", "_parameter"), origins.get(0));
    }

    @Test
    public void retainedExpressionTextHasAnIndependentResettableLimit() {
        SlotTrackingSession.SlotTracker tracker = new SlotTrackingSession(
            SlotSentinelAllocator.allocate(List.of("SELECT 1"), null)
        ).newTracker();
        String expression = "x".repeat(32768);
        tracker.recordLocal("x", "outer");
        for (int i = 0; i < 32; i++) {
            tracker.recordRawExpression(expression);
        }
        org.junit.Assert.assertThrows(SlotTrackingSession.OriginBudgetExceededException.class, () -> tracker.recordRawExpression("x"));
        assertEquals(32, tracker.observedRawExpressions().size());
        assertEquals(32, tracker.observedRawOriginsCopy().size());
        tracker.reset();
        tracker.recordRawExpression(expression);
        assertEquals(List.of(expression), tracker.observedRawExpressions());
    }

    @Test
    public void repeatedLongRawExpressionsFailWithTypedBudgetInForeach() throws Exception {
        String raw = "${" + " ".repeat(32767) + "1}";
        Map<String, Object> result = invokeSandboxScript(
            "<script>SELECT <foreach collection='rows' item='v' separator=','>" + raw + "</foreach></script>",
            "MULTI", Map.of("rows", java.util.Collections.nCopies(33, 1)), null
        );
        assertEquals("FAILED", result.get("status"));
        assertEquals("RAW_ORIGIN_BUDGET_EXCEEDED", result.get("failureStage"));
    }

    @Test
    public void rawOriginBudgetChecksBeforeCopyAndResetsWithTheTracker() {
        SlotTrackingSession.SlotTracker tracker = new SlotTrackingSession(
            SlotSentinelAllocator.allocate(List.of("SELECT 1"), null)
        ).newTracker();
        tracker.recordRawExpression("1");
        for (int i = 0; i < 511; i++) {
            tracker.recordLocal("x", "1");
        }
        // 1 + 1025 * 1023 = 2^20, including each observation itself.
        for (int i = 0; i < 1025; i++) {
            tracker.recordRawExpression("x");
        }
        org.junit.Assert.assertThrows(SlotTrackingSession.OriginBudgetExceededException.class, () -> tracker.recordRawExpression("x"));
        assertEquals(1026, tracker.observedRawExpressions().size());
        assertEquals(1026, tracker.observedRawOriginsCopy().size());
        tracker.reset();
        tracker.recordLocal("x", "outer");
        tracker.pushScope();
        tracker.recordLocal("x", "inner");
        tracker.recordRawExpression("x");
        tracker.popScope();
        tracker.recordRawExpression("x");
        assertEquals(List.of(List.of("x", "outer", "x", "inner"), List.of("x", "outer")), tracker.observedRawOriginsCopy());
    }

    @Test
    public void growingRawOriginHistoriesFailWithATypedBudgetBeforeUnboundedCopying() throws Exception {
        String pair = "<bind name='x' value='1'/>${1}";
        Map<String, Object> result = invokeSandboxScript(
            "<script>SELECT " + pair.repeat(4096) + "</script>", "MULTI", Map.of(), null
        );
        assertEquals("FAILED", result.get("status"));
        assertEquals("RAW_ORIGIN_BUDGET_EXCEEDED", result.get("failureStage"));
    }

    @Test
    public void repeatedScalarValueInterpolationDoesNotAccumulateDuplicateOriginsAndForeachEvaluatesCollectionOnce() throws Exception {
        // 1. Repeated ${value} on a single scalar parameter must keep O(1) origin entries instead of O(n^2) copies
        String repeatedRawXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="demo.RepeatedRawMapper">
              <select id="q">
                SELECT ${value}, ${value}, ${value}, ${value}
              </select>
            </mapper>
            """;
        Map<String, Object> repeatedSandbox = invokeSandboxXml(
            List.of("demo/RepeatedRawMapper.xml"),
            List.of(repeatedRawXml),
            "demo/RepeatedRawMapper.xml",
            "demo.RepeatedRawMapper.q",
            "SELECT",
            "SINGLE",
            "1",
            "java.lang.String"
        );
        assertEquals("READY", repeatedSandbox.get("status"));
        assertEquals("SELECT 1, 1, 1, 1", ((String) repeatedSandbox.get("sql")).trim());
        @SuppressWarnings("unchecked")
        List<List<String>> repeatedOrigins = (List<List<String>>) repeatedSandbox.get("observedRawOrigins");
        assertEquals(4, repeatedOrigins.size());
        for (List<String> origin : repeatedOrigins) {
            assertEquals(List.of("value", "_parameter"), origin);
        }

        // 2. Stateful Iterator collection expression in <foreach> must be evaluated only once
        String iteratorForeachXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="demo.IteratorForeachMapper">
              <select id="q">
                <bind name="it" value="groups.iterator"/>
                SELECT <foreach collection="it.next" item="v" separator=",">#{v}</foreach>
              </select>
            </mapper>
            """;
        Map<String, Object> iterParams = new LinkedHashMap<>();
        iterParams.put("groups", List.of(List.of(10, 20), List.of(30)));
        BoundSql stockIter = stockXmlBoundSql(iteratorForeachXml, "demo.IteratorForeachMapper.q", iterParams);
        Map<String, Object> iterSandbox = invokeSandboxXml(
            List.of("demo/IteratorForeachMapper.xml"),
            List.of(iteratorForeachXml),
            "demo/IteratorForeachMapper.xml",
            "demo.IteratorForeachMapper.q",
            "SELECT",
            "MULTI",
            iterParams,
            null
        );
        assertEquals("READY", iterSandbox.get("status"));
        assertEquals(stockIter.getSql(), iterSandbox.get("sql"));
        assertEquals(2, ((int[]) iterSandbox.get("bindMarkerOffsets")).length);
    }

    @Test
    public void foreachHidesSyntheticKeysFromOptionalLookupsAndKeepsLoopNames() throws Exception {
        String script = """
            <script>
              SELECT 1
              <foreach collection="ids" item="id">
                <if test="__zmybatis_foreach_collection__ != null">WHERE 1 = 0</if>
                <foreach collection="ids" item="n">
                  <if test="__zmybatis_foreach_collection__1 != null">AND 2 = 0</if>
                </foreach>
              </foreach>
              <foreach collection="ids" item="__zmybatis_foreach_collection__">
                <if test="__zmybatis_foreach_collection__ == 1">AND 3 = 3</if>
              </foreach>
            </script>
            """;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("ids", List.of(1));
        for (boolean includeNull : List.of(false, true)) {
            if (includeNull) {
                params.put("__zmybatis_foreach_collection__", null);
            }
            BoundSql stock = stockScriptBoundSql(script, params);
            Map<String, Object> sandbox = invokeSandboxScript(script, "SINGLE", params, "java.util.Map");
            assertEquals("READY", sandbox.get("status"));
            assertEquals(stock.getSql(), sandbox.get("sql"));
        }
    }

    @Test
    public void foreachPreservesCallerAndNestedBindingsNamedLikeSyntheticCollectionKey() throws Exception {
        String script = "<script>"
            + "SELECT ${__zmybatis_foreach_collection__}, "
            + "<foreach collection=\"items\" item=\"outer\" separator=\",\">"
            + "<foreach collection=\"inner\" item=\"inVal\" separator=\",\">"
            + "/*${__zmybatis_foreach_collection__}*/ #{__zmybatis_foreach_collection__}, #{outer}, #{inVal}"
            + "</foreach>"
            + "</foreach>, #{__zmybatis_foreach_collection__}"
            + "</script>";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("__zmybatis_foreach_collection__", "KEEP_USER_VALUE");
        params.put("items", List.of("a", "b"));
        params.put("inner", List.of(1));

        BoundSql stock = stockScriptBoundSql(script, params);
        Map<String, Object> sandbox = invokeSandboxScript(script, "MULTI", params, null);
        assertEquals("READY", sandbox.get("status"));
        assertEquals(stock.getSql(), sandbox.get("sql"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> mappings = (List<Map<String, Object>>) sandbox.get("mappings");
        assertEquals(7, mappings.size());
        assertEquals("KEEP_USER_VALUE", mappings.get(0).get("value"));
        assertEquals("KEEP_USER_VALUE", mappings.get(3).get("value"));
        assertEquals("KEEP_USER_VALUE", mappings.get(6).get("value"));
    }

    @Test
    public void sandboxEnumValueValidatesOrdinalSentinelAndCrossTypeSemantics() {
        SandboxEnumValue alphaUnknown = new SandboxEnumValue("com.acme.Status", "ALPHA", false, -1, Set.of());
        SandboxEnumValue zebraUnknown = new SandboxEnumValue("com.acme.Status", "ZEBRA", false, -1, Set.of());
        SandboxEnumValue otherType = new SandboxEnumValue("com.acme.Other", "ALPHA", false, 0, Set.of());

        assertTrue(alphaUnknown.compareTo(zebraUnknown) < 0);
        assertFalse(alphaUnknown.equals(otherType));
        assertFalse(alphaUnknown.equals("ALPHA"));

        try {
            alphaUnknown.compareTo(otherType);
            fail("Expected cross-type compareTo to throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Expected cross-type ordering failure
        }

        try {
            new SandboxEnumValue("com.acme.Status", "ALPHA", false, -2, Set.of());
            fail("Expected ordinal < -1 to throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Expected invalid ordinal failure
        }
    }

    private static BoundSql stockXmlBoundSql(String mapperXml, String statementId, Object param) {
        Configuration config = new Configuration();
        XMLMapperBuilder builder = new XMLMapperBuilder(
            new ByteArrayInputStream(mapperXml.getBytes(StandardCharsets.UTF_8)),
            config,
            "stock.xml",
            config.getSqlFragments()
        );
        builder.parse();
        MappedStatement ms = config.getMappedStatement(statementId);
        return ms.getBoundSql(param);
    }

    private static BoundSql stockScriptBoundSql(String script, Object param) {
        Configuration config = new Configuration();
        SqlSource source = new XMLLanguageDriver().createSqlSource(
            config,
            script,
            param == null ? null : param.getClass()
        );
        return source.getBoundSql(param);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeSandboxScript(
            String script,
            String payloadKind,
            Object rawPayload,
            String singleTypeName) throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            Class<?> agentClass = Class.forName(
                "com.algorist.zMyBatis.sandbox.MyBatisSandboxAgent",
                true,
                loader
            );
            Method method = agentClass.getMethod(
                "prepareScript",
                String.class,
                String.class,
                Object.class,
                String.class,
                String.class,
                Map.class
            );
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            try {
                return (Map<String, Object>) method.invoke(
                    null,
                    script,
                    payloadKind,
                    rawPayload,
                    singleTypeName,
                    null,
                    Map.of()
                );
            } finally {
                thread.setContextClassLoader(previous);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeSandboxXml(
            List<String> resources,
            List<String> contents,
            String rootResource,
            String statementId,
            String commandType,
            String payloadKind,
            Object rawPayload,
            String singleTypeName) throws Exception {
        try (URLClassLoader loader = createSandboxLoader()) {
            Class<?> agentClass = Class.forName(
                "com.algorist.zMyBatis.sandbox.MyBatisSandboxAgent",
                true,
                loader
            );
            Method method = agentClass.getMethod(
                "prepareXml",
                List.class,
                List.class,
                String.class,
                String.class,
                String.class,
                String.class,
                Object.class,
                String.class,
                String.class,
                Map.class
            );
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(loader);
            try {
                return (Map<String, Object>) method.invoke(
                    null,
                    resources,
                    contents,
                    rootResource,
                    statementId,
                    commandType,
                    payloadKind,
                    rawPayload,
                    singleTypeName,
                    null,
                    Map.of()
                );
            } finally {
                thread.setContextClassLoader(previous);
            }
        }
    }

    private static URLClassLoader createSandboxLoader() throws Exception {
        URL myBatisUrl = Configuration.class.getProtectionDomain().getCodeSource().getLocation();
        URL agentUrl = SandboxAgentAnchor.class.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull(myBatisUrl);
        assertNotNull(agentUrl);
        assertTrue(new File(myBatisUrl.toURI()).exists());
        assertTrue(new File(agentUrl.toURI()).exists());
        return new URLClassLoader(
            new URL[] {myBatisUrl, agentUrl},
            ClassLoader.getPlatformClassLoader()
        );
    }
}
