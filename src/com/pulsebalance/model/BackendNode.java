package com.pulsebalance.model;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class BackendNode {
    private static final int LATENCY_WINDOW = 512;

    private final String id;
    private final String name;
    private final String host;
    private final int port;

    private final AtomicBoolean healthy = new AtomicBoolean(true);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final AtomicLong requestsServed = new AtomicLong(0);
    private final AtomicLong failedRequests = new AtomicLong(0);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicInteger consecutiveSuccesses = new AtomicInteger(0);
    private final AtomicLong lastCheckEpochMs = new AtomicLong(0);
    private final AtomicReference<String> lastCheckStatus = new AtomicReference<>("PENDING");
    private final AtomicInteger processingDelayMs;

    private final double[] latencySamples = new double[LATENCY_WINDOW];
    private int latencyCursor = 0;
    private int latencyCount = 0;
    private final Object latencyLock = new Object();

    public BackendNode(String id, String name, String host, int port, int initialDelayMs) {
        this.id = id;
        this.name = name;
        this.host = host;
        this.port = port;
        this.processingDelayMs = new AtomicInteger(initialDelayMs);
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isHealthy() {
        return healthy.get();
    }

    public void setHealthy(boolean value) {
        healthy.set(value);
    }

    public boolean isRunning() {
        return running.get();
    }

    public void setRunning(boolean value) {
        running.set(value);
    }

    public int getActiveConnections() {
        return activeConnections.get();
    }

    public int incrementActiveConnections() {
        return activeConnections.incrementAndGet();
    }

    public int decrementActiveConnections() {
        return activeConnections.updateAndGet(v -> Math.max(0, v - 1));
    }

    public long getRequestsServed() {
        return requestsServed.get();
    }

    public void recordSuccess(double latencyMs) {
        requestsServed.incrementAndGet();
        synchronized (latencyLock) {
            latencySamples[latencyCursor] = latencyMs;
            latencyCursor = (latencyCursor + 1) % LATENCY_WINDOW;
            if (latencyCount < LATENCY_WINDOW) {
                latencyCount++;
            }
        }
    }

    public void recordFailure() {
        failedRequests.incrementAndGet();
    }

    public long getFailedRequests() {
        return failedRequests.get();
    }

    public double getAverageLatencyMs() {
        synchronized (latencyLock) {
            if (latencyCount == 0) {
                return 0.0;
            }
            double sum = 0.0;
            for (int i = 0; i < latencyCount; i++) {
                sum += latencySamples[i];
            }
            return sum / latencyCount;
        }
    }

    public double getP95LatencyMs() {
        double[] copy;
        synchronized (latencyLock) {
            if (latencyCount == 0) {
                return 0.0;
            }
            copy = Arrays.copyOf(latencySamples, latencyCount);
        }
        Arrays.sort(copy);
        int idx = (int) Math.ceil(0.95 * copy.length) - 1;
        idx = Math.max(0, Math.min(copy.length - 1, idx));
        return copy[idx];
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures.get();
    }

    public int getConsecutiveSuccesses() {
        return consecutiveSuccesses.get();
    }

    public int recordProbeFailure(long nowMs) {
        lastCheckEpochMs.set(nowMs);
        lastCheckStatus.set("FAILED");
        consecutiveSuccesses.set(0);
        return consecutiveFailures.incrementAndGet();
    }

    public int recordProbeSuccess(long nowMs) {
        lastCheckEpochMs.set(nowMs);
        lastCheckStatus.set("OK");
        consecutiveFailures.set(0);
        return consecutiveSuccesses.incrementAndGet();
    }

    public long getLastCheckEpochMs() {
        return lastCheckEpochMs.get();
    }

    public String getLastCheckStatus() {
        return lastCheckStatus.get();
    }

    public int getProcessingDelayMs() {
        return processingDelayMs.get();
    }

    public void setProcessingDelayMs(int delayMs) {
        processingDelayMs.set(delayMs);
    }
}