package com.algorist.zMyBatis.sandbox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.ibatis.reflection.property.PropertyTokenizer;

/**
 * Per-preparation tracking session coordinating dynamically allocated PUA bind-slot sentinels,
 * runtime-observed {@code ${...}} raw interpolation expressions with lexical local-binding
 * origins, and final offset extraction.
 */
final class SlotTrackingSession {
    private static final ThreadLocal<Integer> DTO_TO_STRING_DENY_DEPTH = ThreadLocal.withInitial(() -> 0);

    private final SlotSentinelAllocator.SlotSentinels sentinels;
    private SlotTracker lastTracker;

    static void enterDtoToStringDeny() {
        DTO_TO_STRING_DENY_DEPTH.set(DTO_TO_STRING_DENY_DEPTH.get() + 1);
    }

    static void exitDtoToStringDeny() {
        int next = DTO_TO_STRING_DENY_DEPTH.get() - 1;
        if (next <= 0) {
            DTO_TO_STRING_DENY_DEPTH.remove();
        } else {
            DTO_TO_STRING_DENY_DEPTH.set(next);
        }
    }

    static boolean isDtoToStringDenied() {
        return DTO_TO_STRING_DENY_DEPTH.get() > 0;
    }

    SlotTrackingSession(SlotSentinelAllocator.SlotSentinels sentinels) {
        this.sentinels = sentinels;
    }

    SlotSentinelAllocator.SlotSentinels sentinels() {
        return sentinels;
    }

    SlotTracker newTracker() {
        return new SlotTracker(sentinels);
    }

    boolean isConstantNullSlot(int slot) {
        return lastTracker != null && lastTracker.constantNullSlots.get(slot);
    }

    String foreachLocalRoot(int slot) {
        return lastTracker == null ? null : lastTracker.slotForeachRoots.get(slot);
    }

    String foreachLocalKind(int slot) {
        return lastTracker == null ? null : lastTracker.slotForeachKinds.get(slot);
    }

    void recordExecutedTracker(SlotTracker tracker) {
        this.lastTracker = tracker;
    }

    /**
     * Replaces every sequential PUA sentinel with {@code '?'}, verifies exact slot alignment with
     * MyBatis's {@code ParameterMapping} count, and returns clean SQL plus exact marker offsets.
     */
    ExtractionResult extract(String sqlWithSentinels, int expectedMappingCount) {
        String precheckFailure = validateTrackerState(expectedMappingCount);
        if (precheckFailure != null) {
            return ExtractionResult.failed(precheckFailure);
        }

        char openChar = sentinels.openChar();
        char closeChar = sentinels.closeChar();
        int[] offsets = new int[expectedMappingCount];
        StringBuilder cleanSql = new StringBuilder(sqlWithSentinels.length());
        int expectedSlot = 0;
        int len = sqlWithSentinels.length();

        int i = 0;
        while (i < len) {
            char c = sqlWithSentinels.charAt(i);
            if (c == openChar) {
                int closeIndex = sqlWithSentinels.indexOf(closeChar, i + 1);
                String slotError = validateSentinelSlot(
                    sqlWithSentinels,
                    i,
                    closeIndex,
                    expectedSlot,
                    expectedMappingCount
                );
                if (slotError != null) {
                    return ExtractionResult.failed(slotError);
                }
                offsets[expectedSlot++] = cleanSql.length();
                cleanSql.append('?');
                i = closeIndex + 1;
            } else if (c == closeChar) {
                return ExtractionResult.failed("mybatis-slot-tracking-sentinel-corrupted");
            } else {
                cleanSql.append(c);
                i++;
            }
        }

        String finalSql = cleanSql.toString();
        String postcheckFailure = validateExtractedSql(finalSql, offsets, expectedSlot, expectedMappingCount);
        if (postcheckFailure != null) {
            return ExtractionResult.failed(postcheckFailure);
        }
        return ExtractionResult.ready(
            finalSql,
            offsets,
            List.copyOf(lastTracker.observedRawExpressions()),
            lastTracker.observedRawOriginsCopy()
        );
    }

    private String validateTrackerState(int expectedMappingCount) {
        if (lastTracker == null) {
            return "mybatis-slot-tracking-unobserved";
        }
        if (lastTracker.hasSentinelCollision()) {
            return "mybatis-slot-tracking-sentinel-collision";
        }
        if (lastTracker.slotCount() != expectedMappingCount) {
            return "mybatis-slot-tracking-count-mismatch";
        }
        return null;
    }

    private static String validateSentinelSlot(
            String sql,
            int openIndex,
            int closeIndex,
            int expectedSlot,
            int expectedMappingCount) {
        if (closeIndex < 0 || closeIndex == openIndex + 1) {
            return "mybatis-slot-tracking-sentinel-corrupted";
        }
        int parsedSlot = parseNonNegativeInt(sql, openIndex + 1, closeIndex);
        if (parsedSlot != expectedSlot || expectedSlot >= expectedMappingCount) {
            return "mybatis-slot-tracking-sentinel-order-mismatch";
        }
        return null;
    }

    private String validateExtractedSql(
            String finalSql,
            int[] offsets,
            int expectedSlot,
            int expectedMappingCount) {
        if (expectedSlot != expectedMappingCount) {
            return "mybatis-slot-tracking-slot-count-mismatch";
        }
        for (int offset : offsets) {
            if (offset < 0 || offset >= finalSql.length() || finalSql.charAt(offset) != '?') {
                return "mybatis-slot-tracking-offset-invariant-failed";
            }
        }
        if (sentinels.containsAny(finalSql)) {
            return "mybatis-slot-tracking-sentinel-remained";
        }
        return null;
    }

    private static int parseNonNegativeInt(String text, int start, int end) {
        if (start >= end || end - start > 9) {
            return -1;
        }
        int value = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    static final class OriginBudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    static final class SlotTracker {
        // Bound the entire preparation, including empty observations. Each assignment
        // retains two string references and becomes one Pair in the engine.
        static final int MAX_ORIGIN_ENTRIES = 1 << 20;
        private static final int MAX_RAW_EXPRESSION_CHARS = 1 << 20;
        private int remainingOriginEntries = MAX_ORIGIN_ENTRIES;
        private int remainingRawExpressionChars = MAX_RAW_EXPRESSION_CHARS;
        private final SlotSentinelAllocator.SlotSentinels sentinels;
        private final Set<String> constantNullNames = new HashSet<>();
        private final BitSet shadowedNulls = new BitSet();
        private final BitSet constantNullSlots = new BitSet();
        private int nextSlot = 0;
        private boolean sentinelCollision = false;
        private final List<String> observedRawExpressions = new ArrayList<>();
        private final List<List<String>> observedRawOrigins = new ArrayList<>();
        private final List<String> activeOrigins = new ArrayList<>();
        private final Deque<Integer> scopeStarts = new ArrayDeque<>();
        private final List<String> activeForeachLocals = new ArrayList<>();
        private final Deque<Integer> foreachScopeStarts = new ArrayDeque<>();
        private final Map<Integer, String> slotForeachRoots = new HashMap<>();
        private final Map<Integer, String> slotForeachKinds = new HashMap<>();
        private final Set<Object> dtoFreeContainers =
            Collections.newSetFromMap(new IdentityHashMap<>());
        private int dtoContainerWalks = 0;

        SlotTracker(SlotSentinelAllocator.SlotSentinels sentinels) {
            this.sentinels = sentinels;
        }

        void reset() {
            this.nextSlot = 0;
            this.constantNullNames.clear();
            this.shadowedNulls.clear();
            this.constantNullSlots.clear();
            this.sentinelCollision = false;
            this.observedRawExpressions.clear();
            this.observedRawOrigins.clear();
            this.activeOrigins.clear();
            this.scopeStarts.clear();
            this.activeForeachLocals.clear();
            this.foreachScopeStarts.clear();
            this.slotForeachRoots.clear();
            this.slotForeachKinds.clear();
            this.remainingOriginEntries = MAX_ORIGIN_ENTRIES;
            this.remainingRawExpressionChars = MAX_RAW_EXPRESSION_CHARS;
            this.dtoFreeContainers.clear();
            this.dtoContainerWalks = 0;
        }

        boolean isKnownDtoFree(Object container) {
            return dtoFreeContainers.contains(container);
        }

        void markDtoFree(Object container) {
            dtoFreeContainers.add(container);
        }

        void recordDtoContainerWalk() {
            dtoContainerWalks++;
        }

        int dtoContainerWalks() {
            return dtoContainerWalks;
        }

        void pushScope() {
            scopeStarts.push(activeOrigins.size());
            foreachScopeStarts.push(activeForeachLocals.size());
        }

        void popScope() {
            if (!scopeStarts.isEmpty()) {
                int start = scopeStarts.pop();
                for (int i = activeOrigins.size() - 2; i >= start; i -= 2) {
                    String name = activeOrigins.get(i);
                    if (shadowedNulls.get(i)) {
                        constantNullNames.add(name);
                    } else {
                        constantNullNames.remove(name);
                    }
                }
                activeOrigins.subList(start, activeOrigins.size()).clear();
            }
            if (!foreachScopeStarts.isEmpty()) {
                int start = foreachScopeStarts.pop();
                activeForeachLocals.subList(start, activeForeachLocals.size()).clear();
            }
        }

        void recordLocal(String name, String expression) {
            if (name == null || name.isEmpty()) {
                return;
            }
            String normalized = expression == null ? "" : expression;
            int size = activeOrigins.size();
            // Only consecutive invariant synthetic scalar assignments share an origin.
            if ("value".equals(name) && "_parameter".equals(normalized) && size >= 2
                    && "value".equals(activeOrigins.get(size - 2))
                    && "_parameter".equals(activeOrigins.get(size - 1))) {
                return;
            }
            if (size > MAX_ORIGIN_ENTRIES - 2) {
                throw new OriginBudgetExceededException();
            }
            shadowedNulls.set(size, constantNullNames.remove(name));
            activeOrigins.add(name);
            activeOrigins.add(normalized);
        }

        void recordForeachLocal(String name, String kind, String expression) {
            recordLocal(name, expression);
            if (name != null && !name.isEmpty()) {
                activeForeachLocals.add(name);
                activeForeachLocals.add(kind);
            }
        }

        void recordBind(String name, String expression) {
            recordLocal(name, expression);
            if (name != null && !name.isEmpty()) {
                activeForeachLocals.add(name);
                activeForeachLocals.add("");
            }
            // Stock OGNL has already evaluated this bind. Only its literal null proves
            // independence from DTOs without evaluating an expression a second time.
            if (name != null && !name.isEmpty() && "null".equals(expression.strip())) {
                constantNullNames.add(name);
            }
        }

        void recordNullMapping(String property) {
            if (constantNullNames.contains(property)) {
                constantNullSlots.set(nextSlot);
            }
        }

        void recordForeachMapping(String property) {
            if (property == null || activeForeachLocals.isEmpty()) {
                return;
            }
            String root = new PropertyTokenizer(property).getName();
            for (int i = activeForeachLocals.size() - 2; i >= 0; i -= 2) {
                if (activeForeachLocals.get(i).equals(root)) {
                    String kind = activeForeachLocals.get(i + 1);
                    if (!kind.isEmpty()) {
                        slotForeachRoots.put(nextSlot, root);
                        slotForeachKinds.put(nextSlot, kind);
                    }
                    return;
                }
            }
        }

        String allocateSentinel() {
            int index = nextSlot++;
            return new StringBuilder(12)
                .append(sentinels.openChar())
                .append(index)
                .append(sentinels.closeChar())
                .toString();
        }

        void recordRawExpression(String expression) {
            int cost = activeOrigins.size() + 1;
            String normalized = expression == null ? "" : expression;
            if (cost > remainingOriginEntries || normalized.length() > remainingRawExpressionChars) {
                throw new OriginBudgetExceededException();
            }
            remainingOriginEntries -= cost;
            remainingRawExpressionChars -= normalized.length();
            observedRawExpressions.add(normalized);
            observedRawOrigins.add(List.copyOf(activeOrigins));
        }

        void checkForSentinelCollision(String text) {
            if (sentinels.containsAny(text)) {
                sentinelCollision = true;
            }
        }

        boolean hasSentinelCollision() {
            return sentinelCollision;
        }

        int slotCount() {
            return nextSlot;
        }

        List<String> observedRawExpressions() {
            return observedRawExpressions;
        }

        List<List<String>> observedRawOriginsCopy() {
            return List.copyOf(observedRawOrigins);
        }
    }

    record ExtractionResult(
            boolean success,
            String sql,
            int[] bindMarkerOffsets,
            List<String> observedRawExpressions,
            List<List<String>> observedRawOrigins,
            String failureCode) {
        static ExtractionResult ready(
                String sql,
                int[] bindMarkerOffsets,
                List<String> observedRawExpressions,
                List<List<String>> observedRawOrigins) {
            return new ExtractionResult(
                true,
                sql,
                bindMarkerOffsets,
                observedRawExpressions,
                observedRawOrigins,
                null
            );
        }

        static ExtractionResult failed(String failureCode) {
            return new ExtractionResult(false, null, null, null, null, failureCode);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ExtractionResult other)) {
                return false;
            }
            return success == other.success
                && Objects.equals(sql, other.sql)
                && Arrays.equals(bindMarkerOffsets, other.bindMarkerOffsets)
                && Objects.equals(observedRawExpressions, other.observedRawExpressions)
                && Objects.equals(observedRawOrigins, other.observedRawOrigins)
                && Objects.equals(failureCode, other.failureCode);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                success,
                sql,
                observedRawExpressions,
                observedRawOrigins,
                failureCode
            );
            return 31 * result + Arrays.hashCode(bindMarkerOffsets);
        }

        @Override
        public String toString() {
            return "ExtractionResult[success=" + success
                + ", sql=" + sql
                + ", bindMarkerOffsets=" + Arrays.toString(bindMarkerOffsets)
                + ", observedRawExpressions=" + observedRawExpressions
                + ", observedRawOrigins=" + observedRawOrigins
                + ", failureCode=" + failureCode + "]";
        }
    }
}
