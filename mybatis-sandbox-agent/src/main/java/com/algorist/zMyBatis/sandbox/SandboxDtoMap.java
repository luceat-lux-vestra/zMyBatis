package com.algorist.zMyBatis.sandbox;

import java.util.LinkedHashMap;

/**
 * Sandbox-internal representation of a user DTO object (distinct from a genuine {@link java.util.Map}).
 *
 * <p>Implements {@link java.util.Map} so MyBatis {@code MetaObject} and {@code DynamicContext}
 * resolve property paths without loading application DTO classes, while {@link OgnlSandboxGuard}
 * registers a dedicated OGNL {@code PropertyAccessor} on this class so properties named
 * {@code size}, {@code keys}, {@code keySet}, {@code values}, and {@code isEmpty} read the DTO's
 * own fields instead of {@code MapPropertyAccessor} pseudo-properties.
 */
final class SandboxDtoMap extends LinkedHashMap<String, Object> {
    private static final long serialVersionUID = 1L;

    SandboxDtoMap() {
        super();
    }

    SandboxDtoMap(int initialCapacity) {
        super(initialCapacity);
    }
}
