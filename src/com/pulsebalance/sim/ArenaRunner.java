package com.pulsebalance.sim;

import com.pulsebalance.backend.ExamBackendServer;
import com.pulsebalance.core.EventLog;
import com.pulsebalance.core.HealthChecker;
import com.pulsebalance.core.TcpLoadBalancer;
import com.pulsebalance.model.ArenaResult;
import com.pulsebalance.model.BackendNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class ArenaRunner {
    private final TcpLoadBalancer loadBalancer;
    private final List<ExamBackendServer> servers;
    private final HealthChecker healthChecker;
    private final EventLog eventLog;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<String> phase = new AtomicReference<>("IDLE");
    private final AtomicInteger progressPct = new AtomicInteger(0);
    private final AtomicReference<ArenaResult> lastResult = new AtomicReference<>(null);

    public ArenaRunner(TcpLoadBalancer loadBalancer, List<ExamBackendServer> servers,
                       HealthChecker healthChecker, EventLog eventLog) {
        this.loadBalancer = loadBalancer;
        this.servers = servers;
        this.healthChecker = healthChecker;
        this.eventLog = eventLog;
    }

    public boolean isRunning() {
        return running.get();
    }

    public String getPhase() {
        return phase.get();
    }

    public int getProgressPct() {
        return progressPct.get();
    }

    public ArenaResult getLastResult() {
        return lastResult.get();
    }

    public boolean startBenchmark(int concurrentUsers, int durationPerAlgoSec) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        int users = Math.max(10, Math.min(concurrentUsers, 250));
        int durSec = Math.max(3, Math.min(durationPerAlgoSec, 20));

        phase.set("Preparing backends...");
        progressPct.set(5);

        Thread.ofVirtual().name("arena-runner").start(() -> {
            String previousAlgo = loadBalancer.getAlgorithmName();
            try {
                eventLog.info("ARENA", "Algorithm Arena started (" + users + " users x "
                        + durSec + "s per algorithm)");

                // Ensure all backends are online and verified healthy via real TCP probes
                for (ExamBackendServer s : servers) {
                    if (!s.getNode().isRunning()) {
                        s.restore("arena benchmark");
                    }
                }
                healthChecker.probeAllNow();
                healthChecker.probeAllNow();

                // Phase 1: Round Robin
                phase.set("Phase 1/2: Benchmarking Round Robin");
                progressPct.set(15);
                ArenaResult.AlgorithmStats rr = runPhase("ROUND_ROBIN", users, durSec, 15, 50);

                // Cool-down so active TCP tunnels drain cleanly before Phase 2
                phase.set("Draining connections between phases...");
                progressPct.set(55);
                Thread.sleep(1500);

                // Phase 2: Least Connections
                phase.set("Phase 2/2: Benchmarking Least Connections");
                ArenaResult.AlgorithmStats lc = runPhase("LEAST_CONNECTIONS", users, durSec, 55, 95);

                Verdict verdict = computeVerdict(rr, lc);
                ArenaResult result = new ArenaResult(
                        System.currentTimeMillis(),
                        users,
                        durSec,
                        rr,
                        lc,
                        verdict.winner,
                        verdict.text
                );
                lastResult.set(result);
                progressPct.set(100);
                phase.set("Completed");
                eventLog.info("ARENA", "Algorithm Arena complete — Winner: " + verdict.winner);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                phase.set("Cancelled");
            } finally {
                loadBalancer.switchAlgorithm(previousAlgo);
                running.set(false);
            }
        });
        return true;
    }

    private ArenaResult.AlgorithmStats runPhase(String algoName, int users, int durationSec,
                                                int startPct, int endPct) throws InterruptedException {
        loadBalancer.switchAlgorithm(algoName);

        Map<String, Long> beforeCounts = new LinkedHashMap<>();
        for (ExamBackendServer s : servers) {
            beforeCounts.put(s.getNode().getId(), s.getNode().getRequestsServed());
        }

        AtomicBoolean phaseActive = new AtomicBoolean(true);
        AtomicLong totalReqs = new AtomicLong(0);
        AtomicLong errorReqs = new AtomicLong(0);
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>(2048));
        CountDownLatch finished = new CountDownLatch(users);

        long startMs = System.currentTimeMillis();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < users; i++) {
                pool.submit(() -> {
                    try {
                        while (phaseActive.get() && !Thread.currentThread().isInterrupted()) {
                            LoadGenerator.RequestOutcome out =
                                    LoadGenerator.sendSingleRequest("127.0.0.1", loadBalancer.getListenPort());
                            totalReqs.incrementAndGet();
                            if (out.success()) {
                                latencies.add(out.latencyMs());
                            } else {
                                errorReqs.incrementAndGet();
                            }
                            Thread.sleep(35);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }

            for (int sec = 1; sec <= durationSec; sec++) {
                Thread.sleep(1000);
                int pct = startPct + ((endPct - startPct) * sec) / durationSec;
                progressPct.set(pct);
            }
            phaseActive.set(false);
            finished.await(4, TimeUnit.SECONDS);
        }
        double elapsedSec = Math.max(0.1, (System.currentTimeMillis() - startMs) / 1000.0);

        Map<String, Long> dist = new LinkedHashMap<>();
        for (ExamBackendServer s : servers) {
            BackendNode n = s.getNode();
            long delta = Math.max(0, n.getRequestsServed() - beforeCounts.getOrDefault(n.getId(), 0L));
            dist.put(n.getId(), delta);
        }

        double[] arr;
        synchronized (latencies) {
            arr = new double[latencies.size()];
            for (int i = 0; i < latencies.size(); i++) {
                arr[i] = latencies.get(i);
            }
        }
        double avg = 0.0;
        double p95 = 0.0;
        if (arr.length > 0) {
            double sum = 0.0;
            for (double v : arr) {
                sum += v;
            }
            avg = sum / arr.length;
            Arrays.sort(arr);
            int idx = (int) Math.ceil(0.95 * arr.length) - 1;
            idx = Math.max(0, Math.min(arr.length - 1, idx));
            p95 = arr[idx];
        }

        long total = totalReqs.get();
        long errors = errorReqs.get();
        double rps = total / elapsedSec;
        double errPct = total > 0 ? (errors * 100.0) / total : 0.0;

        return new ArenaResult.AlgorithmStats(
                algoName, total, round2(rps), round2(avg), round2(p95), errors, round2(errPct), dist
        );
    }

    private record Verdict(String winner, String text) {
    }

    private Verdict computeVerdict(ArenaResult.AlgorithmStats rr, ArenaResult.AlgorithmStats lc) {
        int rrScore = 0;
        int lcScore = 0;

        if (lc.throughputRps() > rr.throughputRps() * 1.03) lcScore += 2;
        else if (rr.throughputRps() > lc.throughputRps() * 1.03) rrScore += 2;

        if (lc.p95LatencyMs() < rr.p95LatencyMs() * 0.97) lcScore += 2;
        else if (rr.p95LatencyMs() < lc.p95LatencyMs() * 0.97) rrScore += 2;

        if (lc.errorCount() < rr.errorCount()) lcScore += 1;
        else if (rr.errorCount() < lc.errorCount()) rrScore += 1;

        String winner = lcScore > rrScore ? "LEAST_CONNECTIONS"
                : (rrScore > lcScore ? "ROUND_ROBIN" : "TIE");

        double rpsDiffPct = rr.throughputRps() > 0
                ? ((lc.throughputRps() - rr.throughputRps()) * 100.0) / rr.throughputRps() : 0.0;
        double p95DiffPct = rr.p95LatencyMs() > 0
                ? ((rr.p95LatencyMs() - lc.p95LatencyMs()) * 100.0) / rr.p95LatencyMs() : 0.0;

        StringBuilder sb = new StringBuilder();
        if ("LEAST_CONNECTIONS".equals(winner)) {
            sb.append("Least Connections won this run. ")
                    .append(String.format("It achieved %.1f req/s vs Round Robin's %.1f req/s (%+.1f%%) ",
                            lc.throughputRps(), rr.throughputRps(), rpsDiffPct))
                    .append(String.format("and lowered p95 latency from %.1f ms to %.1f ms (%.1f%% faster). ",
                            rr.p95LatencyMs(), lc.p95LatencyMs(), p95DiffPct))
                    .append("Because the backends have uneven processing delays, Least Connections naturally shifted more traffic onto faster nodes instead of queuing behind slower ones.");
        } else if ("ROUND_ROBIN".equals(winner)) {
            sb.append("Round Robin won this run. ")
                    .append(String.format("It delivered %.1f req/s vs Least Connections' %.1f req/s ",
                            rr.throughputRps(), lc.throughputRps()))
                    .append(String.format("with a p95 latency of %.1f ms vs %.1f ms. ",
                            rr.p95LatencyMs(), lc.p95LatencyMs()))
                    .append("When backend speeds are similar or concurrency is light, Round Robin's O(1) rotation minimizes scheduling overhead.");
        } else {
            sb.append("Statistical tie between Round Robin and Least Connections. ")
                    .append(String.format("Throughput was %.1f vs %.1f req/s and p95 latency was %.1f vs %.1f ms. ",
                            rr.throughputRps(), lc.throughputRps(), rr.p95LatencyMs(), lc.p95LatencyMs()))
                    .append("Increase backend delay asymmetry on the Servers tab to observe stronger divergence.");
        }

        if (rr.errorCount() > 0 || lc.errorCount() > 0) {
            sb.append(String.format(" Errors observed: Round Robin=%d, Least Connections=%d.",
                    rr.errorCount(), lc.errorCount()));
        }
        return new Verdict(winner, sb.toString());
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}