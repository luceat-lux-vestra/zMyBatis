package com.algorist.zMyBatis.core.source;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class JavaEnumMetadataTest {
    @Test
    public void enumPropertiesRetainCapturedFieldsAndConstantsAfterCallerMutation() {
        Set<String> fields = new HashSet<>(Set.of("name", "active"));
        JavaEnumMetadata metadata = new JavaEnumMetadata(List.of("OPEN"), false, fields);
        fields.clear();

        // Java callers can invoke mutators directly on a Kotlin read-only Set.
        Set<String> exposed = metadata.getPropertyNames();
        assertEquals(Set.of("OPEN", "name", "active"), exposed);
        assertThrows(UnsupportedOperationException.class, exposed::clear);
        assertThrows(UnsupportedOperationException.class, () -> exposed.add("extra"));
    }
}
