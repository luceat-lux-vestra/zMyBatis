package com.algorist.zMyBatis.sandbox;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-preparation tracking session coordinating dynamically allocated PUA bind-slot sentinels,
 * runtime-observed {@code ${...}} raw interpolation expressions, and final offset extraction.
 */
final class SlotTrackingSession {
    private final SlotSentinelAllocator.SlotSentinels sentinels;
    private SlotTracker lastTracker;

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
        if (lastTracker == null) {
            return ExtractionResult.failed("mybatis-slot-tracking-unobserved");
        }
        if (lastTracker.hasSentinelCollision()) {
            return ExtractionResult.failed("mybatis-slot-tracking-sentinel-collision");
        }
        if (lastTracker.slotCount() != expectedMappingCount) {
            return ExtractionResult.failed("mybatis-slot-tracking-count-mismatch");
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
                if (closeIndex < 0 || closeIndex == i + 1) {
                    return ExtractionResult.failed("mybatis-slot-tracking-sentinel-corrupted");
                }
                int parsedSlot = parseNonNegativeInt(sqlWithSentinels, i + 1, closeIndex);
                if (parsedSlot != expectedSlot || expectedSlot >= expectedMappingCount) {
                    return ExtractionResult.failed("mybatis-slot-tracking-sentinel-order-mismatch");
                }
                offsets[expectedSlot] = cleanSql.length();
                cleanSql.append('?');
                expectedSlot++;
                i = closeIndex + 1;
            } else if (c == closeChar) {
                return ExtractionResult.failed("mybatis-slot-tracking-sentinel-corrupted");
            } else {
                cleanSql.append(c);
                i++;
            }
        }

        if (expectedSlot != expectedMappingCount) {
            return ExtractionResult.failed("mybatis-slot-tracking-slot-count-mismatch");
        }
        String finalSql = cleanSql.toString();
        for (int offset : offsets) {
            if (offset < 0 || offset >= finalSql.length() || finalSql.charAt(offset) != '?') {
                return ExtractionResult.failed("mybatis-slot-tracking-offset-invariant-failed");
            }
        }
        if (sentinels.containsAny(finalSql)) {
            return ExtractionResult.failed("mybatis-slot-tracking-sentinel-remained");
        }
        return ExtractionResult.ready(
            finalSql,
            offsets,
            List.copyOf(lastTracker.observedRawExpressions())
        );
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

        SlotTracker(SlotSentinelAllocator.SlotSentinels sentinels) {
            this.sentinels = sentinels;
        }

        void reset() {
            this.nextSlot = 0;
            this.sentinelCollision = false;
            this.observedRawExpressions.clear();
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
    }

    record ExtractionResult(
            boolean success,
            String sql,
            int[] bindMarkerOffsets,
            List<String> observedRawExpressions,
            String failureCode) {
        static ExtractionResult ready(
                String sql,
                int[] bindMarkerOffsets,
                List<String> observedRawExpressions) {
            return new ExtractionResult(true, sql, bindMarkerOffsets, observedRawExpressions, null);
        }

        static ExtractionResult failed(String failureCode) {
            return new ExtractionResult(false, null, null, null, failureCode);
        }
    }
}
