package com.algorist.zMyBatis.execution;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Synthetic bytecode controls; no platform API or data. */
@NativeConsoleAnnotationControl.ClassMarker
final class NativeConsoleAnnotationControl {
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    @interface ClassMarker {}

    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @interface DeclarationMarker {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface VisibleMarker {}

    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.PARAMETER)
    @interface ParameterMarker {}

    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE_USE)
    @interface SignatureMarker {}

    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE_USE)
    @interface BodyMarker {}

    @DeclarationMarker
    @VisibleMarker
    public @SignatureMarker String dispatch(@ParameterMarker String value) {
        Object input = value;
        return (@BodyMarker String) input;
    }

    public int dispatch(int value) {
        return value;
    }
}
