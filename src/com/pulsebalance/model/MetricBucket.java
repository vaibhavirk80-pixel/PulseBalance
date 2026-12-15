package com.pulsebalance.model;

import java.util.Map;

public record MetricBucket(
        long timestampMs,
        long requests,
        long failures,
        double avgLatencyMs,
        double p95LatencyMs,
        double errorRatePct,
        Map<String, Long> perServerRequests
) {
}