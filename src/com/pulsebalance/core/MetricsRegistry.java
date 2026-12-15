package com.pulsebalance.core;

import com.pulsebalance.model.BackendNode;
import com.pulsebalance.model.MetricBucket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class MetricsRegistry {
    private static final int GLOBAL_LATENCY_WINDOW = 2048;
    private static final int MAX_BUCKETS = 60;

    private final List<BackendNode> backends;
    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong totalFailures = new AtomicLong(0);
    private final AtomicLong totalRetries = new AtomicLong(0);
    private final AtomicInteger activeConnections = new AtomicInteger(0);

    // Sliding global latency window
    private final double[] globalLatencies = new double[GLOBAL_LATENCY_WINDOW];
    private int globalCursor = 0;
    private int globalCount = 0;
    private final Object globalLatencyLock = new Object();

    // Per-second accumulator
    private final AtomicLong secRequests = new AtomicLong(0);
    private final AtomicLong secFailures = new AtomicLong(0);
    private final Map<String, AtomicLong> secPerServer = new ConcurrentHashMap<>();
    private final List<Double> secLatencies = new ArrayList<>();
    private final Object secLock = new Object();

    private final Deque<MetricBucket> history = new ConcurrentLinkedDeque<>();
    private volatile long currentRps = 0;
    private final ScheduledExecutorService ticker;

    public MetricsRegistry(List<BackendNode> backends) {
        this.backends = backends;
        for (BackendNode node : backends) {
            secPerServer.put(node.getId(), new AtomicLong(0));
        }
        this.ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "metrics-ticker");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        ticker.scheduleAtFixedRate(this::flushSecondBucket, 1, 1, TimeUnit.SECONDS);
    }

    public void stop() {
        ticker.shutdownNow();
    }

    public void incrementActiveConnections() {
        activeConnections.incrementAndGet();
    }

    public void decrementActiveConnections() {
        activeConnections.updateAndGet(v -> Math.max(0, v - 1));
    }

    public void recordRetry() {
        totalRetries.incrementAndGet();
    }

    public void recordSuccess(String backendId, double latencyMs) {
        totalRequests.incrementAndGet();
        secRequests.incrementAndGet();
        AtomicLong srvCounter = secPerServer.get(backendId);
        if (srvCounter != null) {
            srvCounter.incrementAndGet();
        }
        synchronized (globalLatencyLock) {
            globalLatencies[globalCursor] = latencyMs;
            globalCursor = (globalCursor + 1) % GLOBAL_LATENCY_WINDOW;
            if (globalCount < GLOBAL_LATENCY_WINDOW) {
                globalCount++;
            }
        }
        synchronized (secLock) {
            if (secLatencies.size() < 4096) {
                secLatencies.add(latencyMs);
            }
        }
    }

    public void recordFailure() {
        totalRequests.incrementAndGet();
        totalFailures.incrementAndGet();
        secRequests.incrementAndGet();
        secFailures.incrementAndGet();
    }

    private void flushSecondBucket() {
        long reqs = secRequests.getAndSet(0);
        long fails = secFailures.getAndSet(0);
        currentRps = reqs;

        // Do not fabricate time-series buckets before any traffic has occurred
        if (totalRequests.get() == 0) {
            return;
        }

        Map<String, Long> perSrv = new LinkedHashMap<>();
        for (BackendNode node : backends) {
            AtomicLong c = secPerServer.get(node.getId());
            perSrv.put(node.getId(), c != null ? c.getAndSet(0) : 0L);
        }

        double[] sampleCopy;
        synchronized (secLock) {
            sampleCopy = new double[secLatencies.size()];
            for (int i = 0; i < secLatencies.size(); i++) {
                sampleCopy[i] = secLatencies.get(i);
            }
            secLatencies.clear();
        }

        double avg = 0.0;
        double p95 = 0.0;
        if (sampleCopy.length > 0) {
            double sum = 0.0;
            for (double v : sampleCopy) {
                sum += v;
            }
            avg = sum / sampleCopy.length;
            Arrays.sort(sampleCopy);
            int idx = (int) Math.ceil(0.95 * sampleCopy.length) - 1;
            idx = Math.max(0, Math.min(sampleCopy.length - 1, idx));
            p95 = sampleCopy[idx];
        }

        double errRate = reqs > 0 ? (fails * 100.0) / reqs : 0.0;

        MetricBucket bucket = new MetricBucket(
                System.currentTimeMillis(),
                reqs,
                fails,
                round2(avg),
                round2(p95),
                round2(errRate),
                perSrv
        );
        history.addLast(bucket);
        while (history.size() > MAX_BUCKETS) {
            history.pollFirst();
        }
    }

    public long getTotalRequests() {
        return totalRequests.get();
    }

    public long getTotalFailures() {
        return totalFailures.get();
    }

    public long getTotalRetries() {
        return totalRetries.get();
    }

    public int getActiveConnections() {
        return activeConnections.get();
    }

    public long getCurrentRps() {
        return currentRps;
    }

    public double getGlobalAvgLatencyMs() {
        synchronized (globalLatencyLock) {
            if (globalCount == 0) {
                return 0.0;
            }
            double sum = 0.0;
            for (int i = 0; i < globalCount; i++) {
                sum += globalLatencies[i];
            }
            return round2(sum / globalCount);
        }
    }

    public double getGlobalP95LatencyMs() {
        double[] copy;
        synchronized (globalLatencyLock) {
            if (globalCount == 0) {
                return 0.0;
            }
            copy = Arrays.copyOf(globalLatencies, globalCount);
        }
        Arrays.sort(copy);
        int idx = (int) Math.ceil(0.95 * copy.length) - 1;
        idx = Math.max(0, Math.min(copy.length - 1, idx));
        return round2(copy[idx]);
    }

    public List<MetricBucket> getHistory() {
        return new ArrayList<>(history);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}