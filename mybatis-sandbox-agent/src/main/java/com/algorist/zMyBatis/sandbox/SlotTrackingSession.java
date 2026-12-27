package com.algorist.zMyBatis.sandbox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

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

    static final class SlotTracker {
        private final SlotSentinelAllocator.SlotSentinels sentinels;
        private int nextSlot = 0;
        private boolean sentinelCollision = false;
        private final List<String> observedRawExpressions = new ArrayList<>();
        private final List<List<String>> observedRawOrigins = new ArrayList<>();
        private final Deque<List<String>> scopeStack = new ArrayDeque<>();
        private final Set<Object> dtoFreeContainers =
            Collections.newSetFromMap(new IdentityHashMap<>());
        private int dtoContainerWalks = 0;

        SlotTracker(SlotSentinelAllocator.SlotSentinels sentinels) {
            this.sentinels = sentinels;
            this.scopeStack.push(new ArrayList<>());
        }

        void reset() {
            this.nextSlot = 0;
            this.sentinelCollision = false;
            this.observedRawExpressions.clear();
            this.observedRawOrigins.clear();
            this.scopeStack.clear();
            this.scopeStack.push(new ArrayList<>());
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
            List<String> current = scopeStack.peek();
            scopeStack.push(current == null ? new ArrayList<>() : new ArrayList<>(current));
        }

        void popScope() {
            if (scopeStack.size() > 1) {
                scopeStack.pop();
            }
        }

        void recordLocal(String name, String expression) {
            if (name == null || name.isEmpty()) {
                return;
            }
            List<String> current = scopeStack.peek();
            if (current != null) {
                String normalized = expression == null ? "" : expression;
                // Deduplicate only invariant synthetic scalar assignments (e.g. repeated
                // `value -> _parameter` for a single scalar parameter), where no intervening
                // <bind> or <foreach> local can alter the resolved origin chain.
                if ("value".equals(name) && "_parameter".equals(normalized)) {
                    int size = current.size();
                    if (size >= 2
                            && "value".equals(current.get(size - 2))
                            && "_parameter".equals(current.get(size - 1))) {
                        return;
                    }
                }
                current.add(name);
                current.add(normalized);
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
            observedRawExpressions.add(expression == null ? "" : expression);
            List<String> current = scopeStack.peek();
            observedRawOrigins.add(current == null ? new ArrayList<>() : new ArrayList<>(current));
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
            List<List<String>> copy = new ArrayList<>(observedRawOrigins.size());
            for (List<String> entry : observedRawOrigins) {
                copy.add(new ArrayList<>(entry));
            }
            return copy;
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
