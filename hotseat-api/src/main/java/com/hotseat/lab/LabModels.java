package com.hotseat.lab;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class LabModels {

    private LabModels() {
    }

    public record DrillInfo(
            String script,
            String title,
            String phase,
            String description,
            boolean supportsFlashTierQty
    ) {
    }

    public record StartRunRequest(
            String script,
            Integer flashTierQty,
            Boolean resetPgStats,
            String label
    ) {
    }

    public record CustomRunRequest(
            String method,
            String path,
            String body,
            String idempotencyKey,
            Integer vus,
            Integer durationSeconds,
            Integer targetRps,
            Boolean resetPgStats,
            String label
    ) {
    }

    public record RunSnapshot(
            String runId,
            String script,
            String status,
            Instant startedAt,
            Instant finishedAt,
            Integer exitCode,
            String output
    ) {
    }

    public record TierViolation(
            UUID tierId,
            String tierName,
            int totalQuantity,
            int availableQuantity,
            int confirmedQuantity,
            int activeHeldQuantity,
            int bookedQuantity,
            int oversoldQuantity
    ) {
    }

    public record FlashTierSnapshot(
            UUID tierId,
            String name,
            int totalQuantity,
            int availableQuantity,
            int confirmedQuantity,
            int activeHeldQuantity,
            int oversoldQuantity
    ) {
    }

    public record PaymentConservation(
            boolean available,
            boolean passed,
            int gatewaySucceeded,
            int gatewayRefunded,
            int dbConfirmed,
            int dbRefunded,
            int orphanedCharges,
            String note
    ) {
    }

    public record SqlStatRow(
            long calls,
            double totalMs,
            double meanMs,
            String queryPreview
    ) {
    }

    public record AuditReport(
            boolean passed,
            boolean zeroOversellPassed,
            FlashTierSnapshot flashTier,
            List<TierViolation> violations,
            PaymentConservation paymentConservation,
            int stuckExpiredHolds,
            List<SqlStatRow> topQueries,
            Instant auditedAt
    ) {
    }

    public record BenchmarkRecord(
            String id,
            Instant recordedAt,
            String phaseTag,
            String label,
            String drill,
            String catalogReadMode,
            String bookingStrategy,
            String txBoundary,
            boolean virtualThreads,
            long totalRequests,
            double rps,
            double p50Ms,
            double p95Ms,
            Double p99Ms,
            double avgMs,
            double maxMs,
            double errorRatePct,
            int oversoldQuantity,
            int orphanedCharges,
            boolean auditPassed,
            Long topSqlCalls
    ) {
    }

    public record LabState(
            Map<String, Object> activeConfig,
            List<DrillInfo> drills,
            RunSnapshot latestRun,
            Map<String, Object> paymentChaos,
            Map<String, Object> paymentStats,
            String scriptsDir
    ) {
    }
}
