package com.algorist.zMyBatis.sandbox;

import java.lang.reflect.Array;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.binding.MapperMethod;

/**
 * Constructs MyBatis runtime parameter objects and resolves JDK parameter types strictly inside
 * the isolated sandbox classloader so parent-loader {@code MapperMethod.ParamMap} never crosses
 * the boundary.
 *
 * <p>Also reconstructs DTO-tagged {@link AbstractMap.SimpleImmutableEntry} envelopes into
 * {@link SandboxDtoMap} so DTO fields named {@code size}/{@code keys}/{@code keySet}/{@code values}/
 * {@code isEmpty} retain DTO property semantics while genuine {@link Map} instances keep stock
 * {@code MapPropertyAccessor} behavior.
 */
final class SandboxParameterBuilder {
    static final String KIND_NONE = "NONE";
    static final String KIND_SINGLE = "SINGLE";
    static final String KIND_MULTI = "MULTI";
    static final String DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_dto_v1__";
    static final String NESTED_DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_nested_dto_v1__";

    private static final ClassLoader PLATFORM_LOADER = ClassLoader.getPlatformClassLoader();

    private SandboxParameterBuilder() {}

    record BuiltParameter(Object parameterObject, Class<?> parameterType) {}

    static BuiltParameter build(
            String payloadKind,
            Object rawPayload,
            String singleParameterTypeName) {
        if (KIND_NONE.equals(payloadKind)) {
            return new BuiltParameter(null, null);
        }
        if (KIND_SINGLE.equals(payloadKind)) {
            Class<?> parameterType = singleParameterTypeName == null
                ? null
                : resolveJdkType(singleParameterTypeName);
            Object materialized = materializeInbound(rawPayload, new IdentityHashMap<>());
            return new BuiltParameter(materialized, parameterType);
        }
        if (KIND_MULTI.equals(payloadKind)) {
            if (!(rawPayload instanceof Map<?, ?> entries)) {
                throw new IllegalArgumentException("mybatis-sandbox-multi-payload-not-map");
            }
            if (!isJdkOwned(entries.getClass())) {
                throw new IllegalArgumentException("mybatis-sandbox-multi-payload-not-jdk-owned");
            }
            IdentityHashMap<Object, Object> memo = new IdentityHashMap<>();
            MapperMethod.ParamMap<Object> paramMap = new MapperMethod.ParamMap<>();
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("mybatis-sandbox-multi-key-not-string");
                }
                paramMap.put(key, materializeInbound(entry.getValue(), memo));
            }
            return new BuiltParameter(paramMap, MapperMethod.ParamMap.class);
        }
        throw new IllegalArgumentException("mybatis-sandbox-unknown-payload-kind");
    }

    private static Object materializeInbound(
            Object value,
            IdentityHashMap<Object, Object> memo) {
        if (value == null) {
            return null;
        }
        if (memo.containsKey(value)) {
            return memo.get(value);
        }
        if (value instanceof AbstractMap.SimpleImmutableEntry<?, ?> envelope
                && (DTO_ENVELOPE_MARKER.equals(envelope.getKey())
                    || NESTED_DTO_ENVELOPE_MARKER.equals(envelope.getKey()))
                && envelope.getValue() instanceof Map<?, ?> rawDto) {
            boolean ambiguousNested = NESTED_DTO_ENVELOPE_MARKER.equals(envelope.getKey());
            SandboxDtoMap dto = new SandboxDtoMap(rawDto.size(), ambiguousNested);
            memo.put(value, dto);
            for (Map.Entry<?, ?> entry : rawDto.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("mybatis-sandbox-dto-key-not-string");
                }
                dto.put(key, materializeInbound(entry.getValue(), memo));
            }
            return dto;
        }
        if (value instanceof Map<?, ?> rawMap) {
            Map<Object, Object> copy = new LinkedHashMap<>(rawMap.size());
            memo.put(value, copy);
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                copy.put(
                    materializeInbound(entry.getKey(), memo),
                    materializeInbound(entry.getValue(), memo)
                );
            }
            return copy;
        }
        if (value instanceof List<?> rawList) {
            List<Object> copy = new ArrayList<>(rawList.size());
            memo.put(value, copy);
            for (Object item : rawList) {
                copy.add(materializeInbound(item, memo));
            }
            return copy;
        }
        Class<?> type = value.getClass();
        if (type.isArray() && !type.getComponentType().isPrimitive()) {
            int len = Array.getLength(value);
            Object copy = Array.newInstance(type.getComponentType(), len);
            memo.put(value, copy);
            for (int i = 0; i < len; i++) {
                Array.set(copy, i, materializeInbound(Array.get(value, i), memo));
            }
            return copy;
        }
        return value;
    }

    static Class<?> resolveJdkType(String typeName) {
        return switch (typeName) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            default -> {
                try {
                    Class<?> resolved = Class.forName(typeName, false, PLATFORM_LOADER);
                    if (!isJdkOwned(resolved)) {
                        throw new IllegalArgumentException("mybatis-sandbox-parameter-type-not-jdk-owned");
                    }
                    yield resolved;
                } catch (ClassNotFoundException e) {
                    throw new IllegalArgumentException("mybatis-sandbox-parameter-type-unavailable", e);
                }
            }
        };
    }

    static boolean isJdkOwned(Class<?> type) {
        if (type.isPrimitive()) {
            return true;
        }
        if (type.isArray()) {
            return isJdkOwned(type.getComponentType());
        }
        ClassLoader loader = type.getClassLoader();
        return loader == null || loader == PLATFORM_LOADER;
    }
}
