package com.algorist.zMyBatis.sandbox;

import java.util.LinkedHashMap;

/**
 * Sandbox-internal representation of a user DTO object (distinct from a genuine {@link java.util.Map}).
 *
 * <p>Implements {@link java.util.Map} so MyBatis {@code MetaObject} and {@code DynamicContext}
 * resolve property paths without loading application DTO classes, while {@link OgnlSandboxGuard}
 * registers a dedicated OGNL {@code PropertyAccessor} on this class:
 * <ul>
 *   <li>Mapper-identified beans ({@code ambiguousMap == false}) are authoritatively known to be DTOs, so
 *       {@code size}, {@code keys}, {@code keySet}, {@code values}, and {@code isEmpty} read the
 *       DTO's own fields instead of {@code MapPropertyAccessor} pseudo-properties.</li>
 *   <li>XML-only roots and nested objects ({@code ambiguousMap == true}) may be either nested DTOs or
 *       genuine {@link java.util.Map} fields whose Java field type is not loaded in the sandbox;
 *       normal field/key lookups proceed identically via {@code get(name)}, while the five
 *       ambiguous {@code MapPropertyAccessor} pseudo-properties fail closed rather than silently
 *       producing wrong SQL.</li>
 * </ul>
 */
final class SandboxDtoMap extends LinkedHashMap<String, Object> {
    private static final long serialVersionUID = 1L;
    private final boolean ambiguousMap;
    private final boolean untypedProperties;

    SandboxDtoMap(int initialCapacity, boolean ambiguousMap) {
        this(initialCapacity, ambiguousMap, false);
    }

    SandboxDtoMap(int initialCapacity, boolean ambiguousMap, boolean untypedProperties) {
        super(initialCapacity);
        this.ambiguousMap = ambiguousMap;
        this.untypedProperties = untypedProperties;
    }

    boolean isAmbiguousMap() {
        return ambiguousMap;
    }

    // Both the OGNL property accessor and DynamicContext's bare-name fallback use get.
    // Declared but omitted references have explicit null entries from the source projection.
    // Untyped DTO roots (XML-only or uncaptured mapper DTOs) fail closed on any property read.
    @Override
    public Object get(Object key) {
        if (untypedProperties || !containsKey(key)) {
            throw new DtoPropertyUnprovenException();
        }
        return super.get(key);
    }

    static final class DtoPropertyUnprovenException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    @Override
    public String toString() {
        if (SlotTrackingSession.isDtoToStringDenied()) {
            throw new DtoRawInterpolationUnsupportedException();
        }
        return super.toString();
    }

    @Override
    public int size() {
        // This adapter supports named field lookup, not structural Map operations. Both
        // OGNL map literals and decoded caller maps use AbstractMap.equals, which asks
        // its right operand for its size before comparing entries. Refuse that operation
        // even for empty DTOs. The DTO property accessor reads a field named size via get.
        throw new DtoEqualityUnsupportedException();
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if (other == null) {
            return false;
        }
        // Application DTO classes are not loaded in the sandbox, so whether two distinct DTO
        // instances use identity equality or value-based equals() is unproven. Fail closed instead
        // of inheriting LinkedHashMap's entry-based equality.
        throw new DtoEqualityUnsupportedException();
    }

    @Override
    public int hashCode() {
        // Application DTO classes are not loaded in the sandbox, so whether two distinct DTO
        // instances use identity or value-based hashCode()/equals() is unproven. Fail closed when
        // a DTO is hashed (e.g. as an OGNL map key in #{left: 1, right: 2}) instead of assigning
        // identity hashes that bypass equals() and diverge from stock MyBatis map deduplication.
        throw new DtoEqualityUnsupportedException();
    }

    static final class DtoRawInterpolationUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DtoRawInterpolationUnsupportedException() {
            super("mybatis-dto-raw-interpolation-unsupported");
        }
    }

    static final class DtoForEachIterationUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DtoForEachIterationUnsupportedException() {
            super("mybatis-dto-foreach-iteration-unsupported");
        }
    }

    static final class DtoEnumerationUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DtoEnumerationUnsupportedException() {
            super("mybatis-dto-enumeration-unsupported");
        }
    }

    static final class DtoEqualityUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DtoEqualityUnsupportedException() {
            super("mybatis-dto-equality-unsupported");
        }
    }
}
