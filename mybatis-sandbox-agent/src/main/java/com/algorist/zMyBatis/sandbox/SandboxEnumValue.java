package com.algorist.zMyBatis.sandbox;

import java.util.Objects;

/**
 * Sandbox-isolated representation of a Java {@link Enum} value preserving enum type identity,
 * constant name, declaration ordinal, and {@code toString()} override state without class-loading
 * application enum classes inside the sandbox.
 *
 * <p>Mirrors stock MyBatis 3.6.0 shaded OGNL enum semantics:
 * <ul>
 *   <li>Same-type enum {@code ==}/{@code !=} and {@code null} checks match stock OGNL.</li>
 *   <li>Ordering comparisons ({@link #compareTo}) across differing enum types throw
 *       {@link IllegalArgumentException}, matching stock {@code OgnlOps.compareWithConversion};
 *       {@link #equals(Object)} returns {@code false} for non-matching values without throwing.</li>
 *   <li>An {@code ordinal} of {@code -1} denotes unavailable enum declaration-order metadata (when
 *       {@code enumConstants} is absent), in which case {@link #compareTo} falls back to
 *       {@link #constantName()} ordering; values below {@code -1} are rejected at construction.</li>
 *   <li>Calling {@link #toString()} on an enum with a custom {@code toString()} override throws
 *       {@link EnumToStringUnsupportedException} so raw interpolation or string coercion fails
 *       closed instead of silently emitting {@link #constantName()}.</li>
 * </ul>
 */
final class SandboxEnumValue implements Comparable<SandboxEnumValue> {
    private final String enumType;
    private final String constantName;
    private final boolean overridesToString;
    private final int ordinal;
    private final boolean definesNamePropertyGetter;
    private final boolean definesOrdinalPropertyGetter;

    SandboxEnumValue(
            String enumType,
            String constantName,
            boolean overridesToString,
            int ordinal,
            boolean definesNamePropertyGetter,
            boolean definesOrdinalPropertyGetter) {
        this.enumType = Objects.requireNonNull(enumType, "enumType");
        this.constantName = Objects.requireNonNull(constantName, "constantName");
        if (ordinal < -1) {
            throw new IllegalArgumentException("ordinal must be >= -1");
        }
        this.overridesToString = overridesToString;
        this.ordinal = ordinal;
        this.definesNamePropertyGetter = definesNamePropertyGetter;
        this.definesOrdinalPropertyGetter = definesOrdinalPropertyGetter;
    }

    String enumType() {
        return enumType;
    }

    String constantName() {
        return constantName;
    }

    boolean overridesToString() {
        return overridesToString;
    }

    int ordinal() {
        return ordinal;
    }

    boolean definesNamePropertyGetter() {
        return definesNamePropertyGetter;
    }

    boolean definesOrdinalPropertyGetter() {
        return definesOrdinalPropertyGetter;
    }

    @Override
    public int compareTo(SandboxEnumValue other) {
        if (other == null) {
            throw new NullPointerException("Cannot compare SandboxEnumValue to null");
        }
        if (!enumType.equals(other.enumType)) {
            throw new IllegalArgumentException(
                "invalid comparison: " + enumType + " and " + other.enumType
            );
        }
        if (constantName.equals(other.constantName)) {
            return 0;
        }
        if (ordinal >= 0 && other.ordinal >= 0) {
            return Integer.compare(ordinal, other.ordinal);
        }
        return constantName.compareTo(other.constantName);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SandboxEnumValue that
            && enumType.equals(that.enumType)
            && constantName.equals(that.constantName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(enumType, constantName);
    }

    @Override
    public String toString() {
        if (overridesToString) {
            throw new EnumToStringUnsupportedException();
        }
        return constantName;
    }

    static final class EnumToStringUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EnumToStringUnsupportedException() {
            super("mybatis-enum-raw-to-string-unsupported");
        }
    }
}
