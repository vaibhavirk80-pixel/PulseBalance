package com.pulsebalance.sim;

import com.pulsebalance.backend.ExamBackendServer;
import com.pulsebalance.core.EventLog;
import com.pulsebalance.core.MetricsRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class ChaosEngine {
    private static final long CHAOS_TICK_MS = 3500;

    private final List<ExamBackendServer> servers;
    private final MetricsRegistry metrics;
    private final EventLog eventLog;
    private final ScheduledExecutorService scheduler;

    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicInteger killsCount = new AtomicInteger(0);
    private final AtomicInteger restoresCount = new AtomicInteger(0);
    private final AtomicLong startFailures = new AtomicLong(0);
    private final AtomicLong startRequests = new AtomicLong(0);
    private final AtomicLong frozenFailures = new AtomicLong(0);
    private final AtomicLong frozenRequests = new AtomicLong(0);
    private volatile ScheduledFuture<?> task;

    public ChaosEngine(List<ExamBackendServer> servers, MetricsRegistry metrics, EventLog eventLog) {
        this.servers = servers;
        this.metrics = metrics;
        this.eventLog = eventLog;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chaos-engine");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean isActive() {
        return active.get();
    }

    public boolean start() {
        if (!active.compareAndSet(false, true)) {
            return false;
        }
        killsCount.set(0);
        restoresCount.set(0);
        startFailures.set(metrics.getTotalFailures());
        startRequests.set(metrics.getTotalRequests());
        frozenFailures.set(0);
        frozenRequests.set(0);

        eventLog.warn("CHAOS", "Chaos Mode ACTIVATED — randomly killing/restoring backends (minimum 1 always alive)");
        task = scheduler.scheduleAtFixedRate(this::chaosStep, 1200, CHAOS_TICK_MS, TimeUnit.MILLISECONDS);
        return true;
    }

    public boolean stop() {
        if (!active.compareAndSet(true, false)) {
            return false;
        }
        ScheduledFuture<?> current = this.task;
        if (current != null) {
            current.cancel(false);
        }
        long failedDuringChaos = Math.max(0, metrics.getTotalFailures() - startFailures.get());
        long reqsDuringChaos = Math.max(0, metrics.getTotalRequests() - startRequests.get());
        frozenFailures.set(failedDuringChaos);
        frozenRequests.set(reqsDuringChaos);

        // Restore any servers left killed when Chaos Mode ends
        for (ExamBackendServer srv : servers) {
            if (!srv.getNode().isRunning()) {
                srv.restore("chaos mode stopped");
            }
        }

        eventLog.info("CHAOS", "Chaos Mode STOPPED — " + killsCount.get() + " kills, "
                + restoresCount.get() + " restores, " + failedDuringChaos
                + " failed requests out of " + reqsDuringChaos + " requests during chaos");
        return true;
    }

    public void shutdown() {
        stop();
        scheduler.shutdownNow();
    }

    private void chaosStep() {
        if (!active.get()) {
            return;
        }
        List<ExamBackendServer> alive = new ArrayList<>();
        List<ExamBackendServer> dead = new ArrayList<>();
        for (ExamBackendServer s : servers) {
            if (s.getNode().isRunning()) {
                alive.add(s);
            } else {
                dead.add(s);
            }
        }

        boolean shouldKill;
        if (alive.size() <= 1) {
            // Invariant: ALWAYS keep at least one server alive
            shouldKill = false;
        } else if (dead.isEmpty()) {
            shouldKill = true;
        } else {
            shouldKill = ThreadLocalRandom.current().nextBoolean();
        }

        if (shouldKill && alive.size() > 1) {
            ExamBackendServer victim = alive.get(ThreadLocalRandom.current().nextInt(alive.size()));
            if (victim.kill("chaos mode")) {
                killsCount.incrementAndGet();
            }
        } else if (!dead.isEmpty()) {
            ExamBackendServer lucky = dead.get(ThreadLocalRandom.current().nextInt(dead.size()));
            if (lucky.restore("chaos mode")) {
                restoresCount.incrementAndGet();
            }
        }
    }

    public int getKillsCount() {
        return killsCount.get();
    }

    public int getRestoresCount() {
        return restoresCount.get();
    }

    public long getFailuresDuringChaos() {
        if (active.get()) {
            return Math.max(0, metrics.getTotalFailures() - startFailures.get());
        }
        return frozenFailures.get();
    }

    public long getRequestsDuringChaos() {
        if (active.get()) {
            return Math.max(0, metrics.getTotalRequests() - startRequests.get());
        }
        return frozenRequests.get();
    }
}