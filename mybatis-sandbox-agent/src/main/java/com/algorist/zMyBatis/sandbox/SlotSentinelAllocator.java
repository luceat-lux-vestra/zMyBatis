package com.algorist.zMyBatis.sandbox;

import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Dynamically allocates a pair of distinct Private Use Area (U+E000..U+F8FF) sentinel characters
 * proven absent from all source documents/scripts and all inbound parameter payload strings.
 *
 * <p>Never assumes fixed sentinel code points are unused; returns {@code null} (fail-closed) if
 * fewer than two unused PUA characters remain.
 */
final class SlotSentinelAllocator {
    private static final int PUA_START = 0xE000;
    private static final int PUA_END = 0xF8FF;
    private static final int PUA_COUNT = PUA_END - PUA_START + 1;

    private SlotSentinelAllocator() {}

    record SlotSentinels(char openChar, char closeChar) {
        boolean containsAny(String text) {
            if (text == null || text.isEmpty()) {
                return false;
            }
            return text.indexOf(openChar) >= 0 || text.indexOf(closeChar) >= 0;
        }
    }

    static SlotSentinels allocate(Collection<String> sourceTexts, Object inboundPayload) {
        boolean[] used = new boolean[PUA_COUNT];
        if (sourceTexts != null) {
            for (String text : sourceTexts) {
                markString(used, text);
            }
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        markObject(used, inboundPayload, visited);

        int open = -1;
        for (int i = 0; i < PUA_COUNT; i++) {
            if (!used[i]) {
                if (open < 0) {
                    open = PUA_START + i;
                } else {
                    return new SlotSentinels((char) open, (char) (PUA_START + i));
                }
            }
        }
        return null;
    }

    private static void markString(boolean[] used, CharSequence text) {
        if (text == null) {
            return;
        }
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c >= PUA_START && c <= PUA_END) {
                used[c - PUA_START] = true;
            }
        }
    }

    private static void markChar(boolean[] used, char c) {
        if (c >= PUA_START && c <= PUA_END) {
            used[c - PUA_START] = true;
        }
    }

    private static void markObject(boolean[] used, Object value, Set<Object> visited) {
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return;
        }
        if (value instanceof CharSequence cs) {
            markString(used, cs);
            return;
        }
        if (value instanceof Character c) {
            markChar(used, c);
            return;
        }
        if (value instanceof Enum<?> e) {
            markString(used, e.name());
            return;
        }
        if (!visited.add(value)) {
            return;
        }
        if (value instanceof Map.Entry<?, ?> entry) {
            markObject(used, entry.getKey(), visited);
            markObject(used, entry.getValue(), visited);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            markMap(used, map, visited);
            return;
        }
        if (value instanceof Collection<?> collection) {
            markCollection(used, collection, visited);
            return;
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            markArray(used, value, type, visited);
            return;
        }
        // Conservative scan for any other JDK scalar (UUID, Temporal, Date, etc.)
        markString(used, value.toString());
    }

    private static void markMap(boolean[] used, Map<?, ?> map, Set<Object> visited) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            markObject(used, entry.getKey(), visited);
            markObject(used, entry.getValue(), visited);
        }
    }

    private static void markCollection(boolean[] used, Collection<?> collection, Set<Object> visited) {
        for (Object item : collection) {
            markObject(used, item, visited);
        }
    }

    private static void markArray(boolean[] used, Object array, Class<?> type, Set<Object> visited) {
        if (type == char[].class) {
            for (char c : (char[]) array) {
                markChar(used, c);
            }
            return;
        }
        if (!type.getComponentType().isPrimitive()) {
            int len = Array.getLength(array);
            for (int i = 0; i < len; i++) {
                markObject(used, Array.get(array, i), visited);
            }
        }
    }
}
