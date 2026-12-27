package com.algorist.zMyBatis.sandbox;

import java.util.Map;
import org.apache.ibatis.binding.MapperMethod;

/**
 * Constructs MyBatis runtime parameter objects and resolves JDK parameter types strictly inside
 * the isolated sandbox classloader so parent-loader {@code MapperMethod.ParamMap} never crosses
 * the boundary.
 */
final class SandboxParameterBuilder {
    static final String KIND_NONE = "NONE";
    static final String KIND_SINGLE = "SINGLE";
    static final String KIND_MULTI = "MULTI";

    private static final ClassLoader PLATFORM_LOADER = ClassLoader.getPlatformClassLoader();

    private SandboxParameterBuilder() {}

    record BuiltParameter(Object parameterObject, Class<?> parameterType) {}

    @SuppressWarnings("unchecked")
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
            return new BuiltParameter(rawPayload, parameterType);
        }
        if (KIND_MULTI.equals(payloadKind)) {
            if (!(rawPayload instanceof Map<?, ?> entries)) {
                throw new IllegalArgumentException("mybatis-sandbox-multi-payload-not-map");
            }
            if (!isJdkOwned(entries.getClass())) {
                throw new IllegalArgumentException("mybatis-sandbox-multi-payload-not-jdk-owned");
            }
            MapperMethod.ParamMap<Object> paramMap = new MapperMethod.ParamMap<>();
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("mybatis-sandbox-multi-key-not-string");
                }
                paramMap.put(key, entry.getValue());
            }
            return new BuiltParameter(paramMap, MapperMethod.ParamMap.class);
        }
        throw new IllegalArgumentException("mybatis-sandbox-unknown-payload-kind");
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
