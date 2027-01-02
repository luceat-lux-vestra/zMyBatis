package com.algorist.zMyBatis.sandbox;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import org.apache.ibatis.binding.BindingException;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.ReflectionException;
import org.apache.ibatis.reflection.property.PropertyTokenizer;
import org.apache.ibatis.scripting.LanguageDriver;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.ObjectTypeHandler;
import org.apache.ibatis.type.TypeHandler;
import org.apache.ibatis.type.TypeHandlerRegistry;

/**
 * Single reflection entry point executed exclusively inside the isolated child
 * {@code URLClassLoader}.
 *
 * <p>Accepts and returns only JDK-owned values so no MyBatis class or object ever crosses the
 * classloader boundary.
 */
public final class MyBatisSandboxAgent {
    private static final ClassLoader PLATFORM_LOADER = ClassLoader.getPlatformClassLoader();

    private MyBatisSandboxAgent() {}

    public static Map<String, Object> prepareScript(
            String script,
            String payloadKind,
            Object rawPayload,
            String singleParameterTypeName,
            String databaseId,
            Map<String, String> foreachLocalKinds) {
        ClassLoader loader = MyBatisSandboxAgent.class.getClassLoader();
        OgnlSandboxGuard.install(loader);

        SlotSentinelAllocator.SlotSentinels sentinels = SlotSentinelAllocator.allocate(
            Collections.singletonList(script),
            rawPayload
        );
        if (sentinels == null) {
            return failure("INVARIANT", "mybatis-slot-tracking-sentinel-exhausted");
        }
        SlotTrackingSession slotSession = new SlotTrackingSession(sentinels);
        Configuration configuration = createConfiguration(databaseId, slotSession);

        LanguageDriver languageDriver = configuration.getDefaultScriptingLanguageInstance();
        Map<String, Object> driverError = validateLanguageDriver(languageDriver, loader);
        if (driverError != null) {
            return driverError;
        }

        SandboxParameterBuilder.BuiltParameter built = SandboxParameterBuilder.build(
            payloadKind,
            rawPayload,
            singleParameterTypeName
        );
        SqlSource sqlSource = languageDriver.createSqlSource(
            configuration,
            script,
            built.parameterType()
        );
        if (sqlSource == null) {
            return failure("INVARIANT", "mybatis-sql-source-unavailable");
        }
        BoundSql boundSql;
        try {
            boundSql = sqlSource.getBoundSql(built.parameterObject());
        } catch (Throwable failure) {
            Map<String, Object> typed = mapTypedSandboxFailure(failure);
            if (typed != null) {
                return typed;
            }
            throw failure;
        }
        return finalizeBoundSql(
            loader,
            configuration,
            slotSession,
            boundSql,
            built.parameterObject(),
            foreachLocalKinds,
            false
        );
    }

    public static Map<String, Object> prepareXml(
            List<String> documentResources,
            List<String> documentContents,
            String rootResourceIdentity,
            String canonicalStatementId,
            String expectedCommandType,
            String payloadKind,
            Object rawPayload,
            String singleParameterTypeName,
            String databaseId,
            Map<String, String> foreachLocalKinds) {
        ClassLoader loader = MyBatisSandboxAgent.class.getClassLoader();
        OgnlSandboxGuard.install(loader);

        if (documentResources.size() != documentContents.size()) {
            return failure("INVARIANT", "mybatis-xml-document-count-mismatch");
        }

        SlotSentinelAllocator.SlotSentinels sentinels = SlotSentinelAllocator.allocate(
            documentContents,
            rawPayload
        );
        if (sentinels == null) {
            return failure("INVARIANT", "mybatis-slot-tracking-sentinel-exhausted");
        }
        SlotTrackingSession slotSession = new SlotTrackingSession(sentinels);
        Configuration configuration = createConfiguration(databaseId, slotSession);
        parseXmlDocuments(configuration, documentResources, documentContents);

        MappedStatement mappedStatement;
        try {
            mappedStatement = configuration.getMappedStatement(canonicalStatementId);
        } catch (IllegalArgumentException e) {
            return failure("ROOT_STATEMENT_MISSING", e.getClass().getName());
        }
        Map<String, Object> validationFailure = validateXmlMappedStatement(
            mappedStatement,
            rootResourceIdentity,
            expectedCommandType,
            loader
        );
        if (validationFailure != null) {
            return validationFailure;
        }

        SandboxParameterBuilder.BuiltParameter built = SandboxParameterBuilder.build(
            payloadKind,
            rawPayload,
            singleParameterTypeName
        );
        BoundSql boundSql;
        try {
            boundSql = mappedStatement.getBoundSql(built.parameterObject());
        } catch (Throwable failure) {
            Map<String, Object> typed = mapTypedSandboxFailure(failure);
            if (typed != null) {
                return typed;
            }
            throw failure;
        }
        return finalizeBoundSql(
            loader,
            configuration,
            slotSession,
            boundSql,
            built.parameterObject(),
            foreachLocalKinds,
            true
        );
    }

    private static Configuration createConfiguration(
            String databaseId,
            SlotTrackingSession slotSession) {
        Configuration configuration = new Configuration();
        configuration.setObjectWrapperFactory(new SandboxEnumValue.WrapperFactory());
        configuration.getTypeHandlerRegistry().register(UUID.class, ObjectTypeHandler.INSTANCE);
        configuration.getTypeHandlerRegistry().register(
            SandboxEnumValue.class,
            ObjectTypeHandler.INSTANCE
        );
        if (databaseId != null) {
            configuration.setDatabaseId(databaseId);
        }
        SlotTrackingLanguageDriver trackingDriver = new SlotTrackingLanguageDriver(slotSession);
        configuration.getLanguageRegistry().register(trackingDriver);
        configuration.getLanguageRegistry().setDefaultDriverClass(SlotTrackingLanguageDriver.class);
        return configuration;
    }

    private static void parseXmlDocuments(
            Configuration configuration,
            List<String> documentResources,
            List<String> documentContents) {
        for (int i = 0; i < documentResources.size(); i++) {
            String resource = documentResources.get(i);
            String content = documentContents.get(i);
            ByteArrayInputStream input = new ByteArrayInputStream(
                content.getBytes(StandardCharsets.UTF_8)
            );
            XMLMapperBuilder builder = new XMLMapperBuilder(
                input,
                configuration,
                resource,
                configuration.getSqlFragments()
            );
            builder.parse();
        }
    }

    private static Map<String, Object> validateLanguageDriver(
            LanguageDriver languageDriver,
            ClassLoader loader) {
        if (!(languageDriver instanceof SlotTrackingLanguageDriver)) {
            return failure("INVARIANT", "mybatis-language-driver-unavailable");
        }
        if (languageDriver.getClass().getClassLoader() != loader) {
            return failure("INVARIANT", "mybatis-language-driver-not-isolated");
        }
        return null;
    }

    private static Map<String, Object> validateXmlMappedStatement(
            MappedStatement mappedStatement,
            String rootResourceIdentity,
            String expectedCommandType,
            ClassLoader loader) {
        if (mappedStatement == null) {
            return failure("ROOT_STATEMENT_MISSING", null);
        }
        if (!rootResourceIdentity.equals(mappedStatement.getResource())) {
            return failure("ROOT_RESOURCE_MISMATCH", null);
        }
        SqlCommandType commandType = mappedStatement.getSqlCommandType();
        if (commandType == null) {
            return failure("INVARIANT", "mybatis-sql-command-type-unavailable");
        }
        if (!commandType.name().equals(expectedCommandType)) {
            return failure("STATEMENT_KIND_MISMATCH", null);
        }
        return validateLanguageDriver(mappedStatement.getLang(), loader);
    }

    private static Map<String, Object> mapTypedSandboxFailure(Throwable failure) {
        if (hasCauseOfType(failure, SlotTrackingSession.OriginBudgetExceededException.class)) {
            return failure("RAW_ORIGIN_BUDGET_EXCEEDED", null);
        }
        if (hasCauseOfType(failure, SlotTrackingXmlScriptBuilder.TrimOverrideUnsupportedException.class)) {
            return failure("TRIM_OVERRIDE_UNSUPPORTED", null);
        }
        if (hasCauseOfType(failure, SandboxDtoMap.DtoPropertyUnprovenException.class)) {
            return failure("DTO_PROPERTY_UNPROVEN", null);
        }
        if (hasDtoRawInterpolationFailure(failure)) {
            return failure("DTO_RAW_INTERPOLATION_UNSUPPORTED", null);
        }
        if (hasDtoForEachIterationFailure(failure)) {
            return failure("DTO_FOREACH_ITERATION_UNSUPPORTED", null);
        }
        if (hasCauseOfType(failure, SandboxDtoMap.DtoEnumerationUnsupportedException.class)) {
            return failure("DTO_ENUMERATION_UNSUPPORTED", null);
        }
        if (hasDtoEqualityFailure(failure)) {
            return failure("DTO_EQUALITY_UNSUPPORTED", null);
        }
        if (hasEnumToStringFailure(failure)) {
            return failure("ENUM_TO_STRING_UNSUPPORTED", null);
        }
        return null;
    }

    private static Map<String, Object> finalizeBoundSql(
            ClassLoader loader,
            Configuration configuration,
            SlotTrackingSession slotSession,
            BoundSql boundSql,
            Object parameterObject,
            Map<String, String> foreachLocalKinds,
            boolean rejectBlankSql) {
        if (boundSql == null) {
            return failure("INVARIANT", "mybatis-bound-sql-unavailable");
        }
        String rawSql = boundSql.getSql();
        if (rawSql == null) {
            return failure("INVARIANT", "mybatis-bound-sql-text-unavailable");
        }
        List<ParameterMapping> mappings = boundSql.getParameterMappings();
        if (mappings == null) {
            return failure("INVARIANT", "mybatis-parameter-mappings-unavailable");
        }

        SlotTrackingSession.ExtractionResult extracted = slotSession.extract(rawSql, mappings.size());
        if (!extracted.success()) {
            return failure("INVARIANT", extracted.failureCode());
        }
        if (rejectBlankSql && extracted.sql().isBlank()) {
            return failure("EMPTY_SQL", null);
        }

        List<Map<String, Object>> snapshots;
        try {
            snapshots = snapshotMappings(
                loader,
                configuration,
                boundSql,
                parameterObject,
                mappings,
                slotSession,
                foreachLocalKinds
            );
        } catch (SandboxDtoMap.DtoPropertyUnprovenException failure) {
            return failure("DTO_PROPERTY_UNPROVEN", null);
        }
        for (int i = 0; i < snapshots.size(); i++) {
            snapshots.get(i).put("constantNullBinding", slotSession.isConstantNullSlot(i));
        }
        return ready(
            extracted.sql(),
            XMLLanguageDriver.class.getName(),
            snapshots,
            extracted.bindMarkerOffsets(),
            extracted.observedRawExpressions(),
            extracted.observedRawOrigins()
        );
    }

    private static List<Map<String, Object>> snapshotMappings(
            ClassLoader loader,
            Configuration configuration,
            BoundSql boundSql,
            Object parameterObject,
            List<ParameterMapping> mappings,
            Map<String, String> foreachLocalKinds) {
        return snapshotMappings(loader, configuration, boundSql, parameterObject, mappings, null, foreachLocalKinds);
    }

    private static List<Map<String, Object>> snapshotMappings(
            ClassLoader loader,
            Configuration configuration,
            BoundSql boundSql,
            Object parameterObject,
            List<ParameterMapping> mappings,
            SlotTrackingSession slotSession,
            Map<String, String> foreachLocalKinds) {
        List<Map<String, Object>> snapshots = new ArrayList<>(mappings.size());
        for (int i = 0; i < mappings.size(); i++) {
            ParameterMapping mapping = mappings.get(i);
            if (mapping == null) {
                throw new IllegalStateException("mybatis-null-parameter-mapping");
            }
            snapshots.add(
                snapshotMapping(
                    loader,
                    configuration,
                    boundSql,
                    parameterObject,
                    mapping,
                    slotSession,
                    foreachLocalKinds,
                    i
                )
            );
        }
        return snapshots;
    }

    private static Map<String, Object> snapshotMapping(
            ClassLoader loader,
            Configuration configuration,
            BoundSql boundSql,
            Object parameterObject,
            ParameterMapping mapping,
            SlotTrackingSession slotSession,
            Map<String, String> foreachLocalKinds,
            int slotIndex) {
        String property = mapping.getProperty();
        boolean additional = property != null && boundSql.hasAdditionalParameter(property);
        boolean capturedValue = mapping.hasValue();

        String foreachLocalRoot = null;
        String foreachLocalKind = null;
        if (capturedValue && property != null && foreachLocalKinds != null && !foreachLocalKinds.isEmpty()) {
            if (slotSession != null) {
                String activeRoot = slotSession.foreachLocalRoot(slotIndex);
                String activeKind = slotSession.foreachLocalKind(slotIndex);
                if (activeRoot != null && activeKind != null && activeKind.equals(foreachLocalKinds.get(activeRoot))) {
                    foreachLocalRoot = activeRoot;
                    foreachLocalKind = activeKind;
                }
            } else {
                String root = new PropertyTokenizer(property).getName();
                String kind = foreachLocalKinds.get(root);
                if (kind != null) {
                    foreachLocalRoot = root;
                    foreachLocalKind = kind;
                }
            }
        }

        boolean valueReady;
        Object copiedValue = null;
        boolean copiedEnumName = false;
        boolean valueBindingFailure = false;
        String valueDiagnosticType = null;

        if (property == null) {
            valueReady = true;
        } else {
            try {
                Object rawValue = resolveRuntimeValue(
                    configuration,
                    boundSql,
                    mapping,
                    property,
                    capturedValue,
                    additional,
                    parameterObject
                );
                CrossLoaderCopy copy = copyAcrossLoader(rawValue, loader);
                if (copy.supported) {
                    valueReady = true;
                    copiedValue = copy.value;
                    copiedEnumName = rawValue instanceof SandboxEnumValue;
                } else {
                    valueReady = false;
                    valueBindingFailure = false;
                    valueDiagnosticType = copy.unsupportedTypeName;
                }
            } catch (Throwable failure) {
                rethrowFatal(failure);
                if (hasCauseOfType(failure, SandboxDtoMap.DtoPropertyUnprovenException.class)) {
                    throw new SandboxDtoMap.DtoPropertyUnprovenException();
                }
                valueReady = false;
                valueBindingFailure = hasBindingFailure(failure);
                valueDiagnosticType = deepestDiagnosticType(failure);
            }
        }

        MappingMetadata metadata = valueReady
            ? effectiveMappingMetadata(configuration, mapping, copiedValue, copiedEnumName)
            : rawMappingMetadata(mapping);

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("property", property);
        entry.put("additionalParameter", additional);
        entry.put("capturedValue", capturedValue);
        entry.put("foreachLocalRoot", foreachLocalRoot);
        entry.put("foreachLocalKind", foreachLocalKind);
        entry.put("valueReady", valueReady);
        entry.put("value", copiedValue);
        entry.put("valueBindingFailure", valueBindingFailure);
        entry.put("valueDiagnosticType", valueDiagnosticType);
        entry.put("mappingJavaTypeIdentity", metadata.javaTypeIdentity);
        entry.put("jdbcTypeIdentity", metadata.jdbcTypeIdentity);
        entry.put("effectiveJdbcTypeIdentity", metadata.effectiveJdbcTypeIdentity);
        entry.put("typeHandlerIdentity", metadata.typeHandlerIdentity);
        entry.put("parameterMode", metadata.parameterMode);
        entry.put("numericScale", metadata.numericScale);
        return entry;
    }

    private static Object resolveRuntimeValue(
            Configuration configuration,
            BoundSql boundSql,
            ParameterMapping mapping,
            String property,
            boolean capturedValue,
            boolean additional,
            Object parameterObject) {
        if (capturedValue) {
            return mapping.getValue();
        }
        if (additional) {
            return boundSql.getAdditionalParameter(property);
        }
        if (parameterObject == null) {
            return null;
        }
        TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
        if (registry.hasTypeHandler(parameterObject.getClass())) {
            return parameterObject;
        }
        MetaObject metaObject = configuration.newMetaObject(parameterObject);
        return metaObject.getValue(property);
    }

    private static MappingMetadata effectiveMappingMetadata(
            Configuration configuration,
            ParameterMapping mapping,
            Object runtimeValue,
            boolean copiedEnumName) {
        JdbcType mappingJdbcType = mapping.getJdbcType();
        JdbcType effectiveJdbcType = (runtimeValue == null && mappingJdbcType == null)
            ? configuration.getJdbcTypeForNull()
            : mappingJdbcType;
        // A typed bind alias can retain the sandbox wrapper's placeholder handler.
        // Normalize only VARCHAR; EnumTypeHandler.setNonNullParameter uses
        // setObject(..., jdbcType.TYPE_CODE) for non-null jdbcType, so CHAR sends
        // BPCHAR/CHAR (not VARCHAR/VARCHAR2) and NVARCHAR selects national handlers.
        boolean enumAlias = copiedEnumName && mapping.getJavaType() == SandboxEnumValue.class
            && mapping.getTypeHandler() == ObjectTypeHandler.INSTANCE && mappingJdbcType == JdbcType.VARCHAR;
        TypeHandler<?> mappingHandler = enumAlias ? null : mapping.getTypeHandler();
        TypeHandler<?> effectiveHandler = resolveEffectiveHandler(
            configuration,
            mappingHandler,
            runtimeValue,
            effectiveJdbcType
        );
        String effectiveJavaType = resolveEffectiveJavaType(
            mappingHandler,
            mapping.getJavaType(),
            runtimeValue
        );
        return new MappingMetadata(
            effectiveJavaType,
            jdbcTypeName(mappingJdbcType),
            jdbcTypeName(effectiveJdbcType),
            className(effectiveHandler),
            mapping.getMode() == null ? null : mapping.getMode().name(),
            mapping.getNumericScale()
        );
    }

    private static TypeHandler<?> resolveEffectiveHandler(
            Configuration configuration,
            TypeHandler<?> mappingHandler,
            Object runtimeValue,
            JdbcType effectiveJdbcType) {
        if (mappingHandler != null) {
            return mappingHandler;
        }
        if (runtimeValue == null) {
            return ObjectTypeHandler.INSTANCE;
        }
        TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
        TypeHandler<?> effectiveHandler = registry.getTypeHandler(
            runtimeValue.getClass(),
            effectiveJdbcType
        );
        if (effectiveHandler == null && effectiveJdbcType != null) {
            effectiveHandler = registry.getTypeHandler(effectiveJdbcType);
        }
        if (effectiveHandler == null && runtimeValue instanceof UUID) {
            // Mirror stock fallback for java.util.UUID while keeping unsupported structured types
            // (List/Map/non-byte[]) fail-closed.
            return ObjectTypeHandler.INSTANCE;
        }
        return effectiveHandler;
    }

    private static String resolveEffectiveJavaType(
            TypeHandler<?> mappingHandler,
            Class<?> mappingJavaType,
            Object runtimeValue) {
        if (mappingHandler != null) {
            return mappingJavaType == null ? null : mappingJavaType.getName();
        }
        if (runtimeValue != null) {
            return runtimeValue.getClass().getName();
        }
        if (mappingJavaType != null) {
            return mappingJavaType.getName();
        }
        return Object.class.getName();
    }

    private static String jdbcTypeName(JdbcType jdbcType) {
        return jdbcType == null ? null : jdbcType.name();
    }

    private static String className(Object instance) {
        return instance == null ? null : instance.getClass().getName();
    }

    private static MappingMetadata rawMappingMetadata(ParameterMapping mapping) {
        Class<?> mappingJavaType = mapping.getJavaType();
        JdbcType mappingJdbcType = mapping.getJdbcType();
        TypeHandler<?> mappingHandler = mapping.getTypeHandler();
        return new MappingMetadata(
            mappingJavaType == null ? null : mappingJavaType.getName(),
            mappingJdbcType == null ? null : mappingJdbcType.name(),
            mappingJdbcType == null ? null : mappingJdbcType.name(),
            mappingHandler == null ? null : mappingHandler.getClass().getName(),
            mapping.getMode() == null ? null : mapping.getMode().name(),
            mapping.getNumericScale()
        );
    }

    private static CrossLoaderCopy copyAcrossLoader(Object value, ClassLoader sandboxLoader) {
        if (value == null) {
            return CrossLoaderCopy.ready(null);
        }
        if (value instanceof SandboxEnumValue enumValue) {
            return CrossLoaderCopy.ready(enumValue.constantName());
        }
        if (value instanceof Map<?, ?> map) {
            return copyMapAcrossLoader(map, sandboxLoader);
        }
        if (value instanceof List<?> list) {
            return copyListAcrossLoader(list, sandboxLoader);
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return copyArrayAcrossLoader(value, type, sandboxLoader);
        }
        ClassLoader valueLoader = type.getClassLoader();
        if (valueLoader == sandboxLoader) {
            return CrossLoaderCopy.unsupported(type.getName());
        }
        if (valueLoader == null || valueLoader == PLATFORM_LOADER) {
            return CrossLoaderCopy.ready(value);
        }
        return CrossLoaderCopy.unsupported(type.getName());
    }

    private static CrossLoaderCopy copyMapAcrossLoader(Map<?, ?> map, ClassLoader sandboxLoader) {
        Map<Object, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            CrossLoaderCopy copiedKey = copyAcrossLoader(entry.getKey(), sandboxLoader);
            if (!copiedKey.supported) {
                return copiedKey;
            }
            CrossLoaderCopy copiedValue = copyAcrossLoader(entry.getValue(), sandboxLoader);
            if (!copiedValue.supported) {
                return copiedValue;
            }
            copy.put(copiedKey.value, copiedValue.value);
        }
        return CrossLoaderCopy.ready(copy);
    }

    private static CrossLoaderCopy copyListAcrossLoader(List<?> list, ClassLoader sandboxLoader) {
        List<Object> copy = new ArrayList<>(list.size());
        for (Object item : list) {
            CrossLoaderCopy copied = copyAcrossLoader(item, sandboxLoader);
            if (!copied.supported) {
                return copied;
            }
            copy.add(copied.value);
        }
        return CrossLoaderCopy.ready(copy);
    }

    private static CrossLoaderCopy copyArrayAcrossLoader(
            Object array,
            Class<?> arrayType,
            ClassLoader sandboxLoader) {
        Class<?> componentType = arrayType.getComponentType();
        if (!componentType.isPrimitive() && !SandboxParameterBuilder.isJdkOwned(componentType)) {
            return CrossLoaderCopy.unsupported(arrayType.getName());
        }
        int size = Array.getLength(array);
        Object copy = Array.newInstance(componentType, size);
        for (int i = 0; i < size; i++) {
            CrossLoaderCopy copied = copyAcrossLoader(Array.get(array, i), sandboxLoader);
            if (!copied.supported) {
                return copied;
            }
            try {
                Array.set(copy, i, copied.value);
            } catch (IllegalArgumentException e) {
                return CrossLoaderCopy.unsupported(arrayType.getName());
            }
        }
        return CrossLoaderCopy.ready(copy);
    }

    private static Map<String, Object> ready(
            String sql,
            String languageDriverIdentity,
            List<Map<String, Object>> mappings,
            int[] bindMarkerOffsets,
            List<String> observedRawExpressions,
            List<List<String>> observedRawOrigins) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "READY");
        result.put("sql", sql);
        result.put("languageDriverIdentity", languageDriverIdentity);
        result.put("mappings", mappings);
        result.put("bindMarkerOffsets", bindMarkerOffsets);
        result.put("observedRawExpressions", new ArrayList<>(observedRawExpressions));
        result.put("observedRawOrigins", observedRawOrigins);
        return result;
    }

    private static Map<String, Object> failure(String failureStage, String diagnosticType) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "FAILED");
        result.put("failureStage", failureStage);
        result.put("diagnosticType", diagnosticType);
        return result;
    }

    private static boolean hasDtoRawInterpolationFailure(Throwable failure) {
        return hasCauseOfType(failure, SandboxDtoMap.DtoRawInterpolationUnsupportedException.class);
    }

    private static boolean hasDtoForEachIterationFailure(Throwable failure) {
        return hasCauseOfType(failure, SandboxDtoMap.DtoForEachIterationUnsupportedException.class);
    }

    private static boolean hasDtoEqualityFailure(Throwable failure) {
        return hasCauseOfType(failure, SandboxDtoMap.DtoEqualityUnsupportedException.class);
    }

    private static boolean hasEnumToStringFailure(Throwable failure) {
        return hasCauseOfType(failure, SandboxEnumValue.EnumToStringUnsupportedException.class);
    }

    private static boolean hasCauseOfType(Throwable failure, Class<? extends Throwable> expected) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            if (expected.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean hasBindingFailure(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            if (current instanceof BindingException || current instanceof ReflectionException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String deepestDiagnosticType(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        Throwable last = failure;
        while (current != null && visited.add(current)) {
            last = current;
            current = current.getCause();
        }
        return last.getClass().getName();
    }

    private static void rethrowFatal(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            if (current instanceof Error error) {
                throw error;
            }
            if (current instanceof CancellationException cancellation) {
                throw cancellation;
            }
            current = current.getCause();
        }
    }

    private record MappingMetadata(
            String javaTypeIdentity,
            String jdbcTypeIdentity,
            String effectiveJdbcTypeIdentity,
            String typeHandlerIdentity,
            String parameterMode,
            Integer numericScale) {}

    private record CrossLoaderCopy(boolean supported, Object value, String unsupportedTypeName) {
        static CrossLoaderCopy ready(Object value) {
            return new CrossLoaderCopy(true, value, null);
        }

        static CrossLoaderCopy unsupported(String typeName) {
            return new CrossLoaderCopy(false, null, typeName);
        }
    }
}
