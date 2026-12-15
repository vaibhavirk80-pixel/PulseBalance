package com.pulsebalance.model;

import java.util.Map;

public record ArenaResult(
        long completedAtMs,
        int concurrentUsers,
        int durationPerAlgoSec,
        AlgorithmStats roundRobin,
        AlgorithmStats leastConnections,
        String winner,
        String verdict
) {
    public record AlgorithmStats(
            String algorithm,
            long totalRequests,
            double throughputRps,
            double avgLatencyMs,
            double p95LatencyMs,
            long errorCount,
            double errorRatePct,
            Map<String, Long> distribution
    ) {
    }
}