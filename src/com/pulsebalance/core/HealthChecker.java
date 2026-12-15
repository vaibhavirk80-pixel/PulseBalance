package com.pulsebalance.core;

import com.pulsebalance.model.BackendNode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class HealthChecker {
    private static final int PROBE_INTERVAL_SEC = 2;
    private static final int PROBE_TIMEOUT_MS = 700;
    private static final int FAILURE_THRESHOLD = 2;
    private static final int SUCCESS_THRESHOLD = 2;

    private final List<BackendNode> backends;
    private final EventLog eventLog;
    private final ScheduledExecutorService scheduler;

    public HealthChecker(List<BackendNode> backends, EventLog eventLog) {
        this.backends = backends;
        this.eventLog = eventLog;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "health-checker");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        scheduler.scheduleAtFixedRate(this::probeAllSafe, 1, PROBE_INTERVAL_SEC, TimeUnit.SECONDS);
        eventLog.info("HEALTH", "Active TCP health checker started (interval=2s, fail=2, recover=2)");
    }

    public void stop() {
        scheduler.shutdownNow();
    }

    public void probeAllNow() {
        probeAllSafe();
    }

    private void probeAllSafe() {
        for (BackendNode node : backends) {
            probeNode(node);
        }
    }

    private void probeNode(BackendNode node) {
        long now = System.currentTimeMillis();
        boolean reachable = false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(node.getHost(), node.getPort()), PROBE_TIMEOUT_MS);
            reachable = true;
        } catch (IOException ignored) {
            reachable = false;
        }

        if (reachable) {
            int successes = node.recordProbeSuccess(now);
            if (!node.isHealthy() && successes >= SUCCESS_THRESHOLD) {
                node.setHealthy(true);
                eventLog.info("HEALTH",
                        node.getName() + " (:" + node.getPort() + ") RESTORED to active pool after "
                                + SUCCESS_THRESHOLD + " consecutive successful TCP probes");
            }
        } else {
            int failures = node.recordProbeFailure(now);
            if (node.isHealthy() && failures >= FAILURE_THRESHOLD) {
                node.setHealthy(false);
                eventLog.error("HEALTH",
                        node.getName() + " (:" + node.getPort() + ") REMOVED from active pool after "
                                + FAILURE_THRESHOLD + " consecutive failed TCP probes");
            }
        }
    }
}