package com.pulsebalance.sim;

import com.pulsebalance.core.EventLog;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class LoadGenerator {
    private static final int MAX_USERS = 500;
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int READ_TIMEOUT_MS = 5000;

    // Result Day Rush ramp profile: 50 -> 500 -> 50 concurrent users
    private static final int[][] RUSH_STAGES = {
            {50, 4},
            {150, 5},
            {300, 6},
            {500, 8},
            {300, 5},
            {120, 4},
            {50, 3}
    };

    private final String targetHost;
    private final int targetPort;
    private final EventLog eventLog;

    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicReference<String> mode = new AtomicReference<>("IDLE");
    private final AtomicInteger targetUsers = new AtomicInteger(0);
    private final AtomicInteger progressPct = new AtomicInteger(0);
    private final AtomicReference<String> stageLabel = new AtomicReference<>("Idle");

    private volatile ExecutorService workerPool;
    private volatile Thread controllerThread;

    public LoadGenerator(String targetHost, int targetPort, EventLog eventLog) {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.eventLog = eventLog;
    }

    public boolean isActive() {
        return active.get();
    }

    public String getMode() {
        return mode.get();
    }

    public int getTargetUsers() {
        return targetUsers.get();
    }

    public int getProgressPct() {
        return progressPct.get();
    }

    public String getStageLabel() {
        return stageLabel.get();
    }

    public boolean startResultDayRush() {
        if (!active.compareAndSet(false, true)) {
            return false;
        }
        mode.set("RESULT_DAY_RUSH");
        progressPct.set(0);
        stageLabel.set("Ramping to 50 users");
        eventLog.info("TRAFFIC", "Result Day Rush started (50 -> 500 -> 50 concurrent virtual students)");

        launchWorkers(MAX_USERS);
        controllerThread = Thread.ofVirtual().name("rush-controller").start(() -> {
            int totalSeconds = 0;
            for (int[] s : RUSH_STAGES) {
                totalSeconds += s[1];
            }
            int elapsed = 0;
            try {
                for (int[] stage : RUSH_STAGES) {
                    if (!active.get()) {
                        break;
                    }
                    int users = stage[0];
                    int durationSec = stage[1];
                    targetUsers.set(users);
                    stageLabel.set(users + " concurrent students");
                    eventLog.info("TRAFFIC", "Result Day Rush stage: " + users + " concurrent users (" + durationSec + "s)");

                    for (int sec = 0; sec < durationSec && active.get(); sec++) {
                        Thread.sleep(1000);
                        elapsed++;
                        progressPct.set(Math.min(100, (elapsed * 100) / totalSeconds));
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                stopInternal("Result Day Rush finished");
            }
        });
        return true;
    }

    public boolean startCustomLoad(int users, int durationSec) {
        if (!active.compareAndSet(false, true)) {
            return false;
        }
        int clampedUsers = Math.max(1, Math.min(users, MAX_USERS));
        int clampedSec = Math.max(3, Math.min(durationSec, 120));

        mode.set("CUSTOM");
        targetUsers.set(clampedUsers);
        progressPct.set(0);
        stageLabel.set(clampedUsers + " users (" + clampedSec + "s)");
        eventLog.info("TRAFFIC", "Custom load started: " + clampedUsers + " concurrent users for " + clampedSec + "s");

        launchWorkers(clampedUsers);
        controllerThread = Thread.ofVirtual().name("custom-load-controller").start(() -> {
            try {
                for (int sec = 1; sec <= clampedSec && active.get(); sec++) {
                    Thread.sleep(1000);
                    progressPct.set((sec * 100) / clampedSec);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                stopInternal("Custom load finished");
            }
        });
        return true;
    }

    public boolean stop() {
        if (!active.get()) {
            return false;
        }
        stopInternal("Load stopped by operator");
        return true;
    }

    private void stopInternal(String reason) {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        targetUsers.set(0);
        mode.set("IDLE");
        progressPct.set(0);
        stageLabel.set("Idle");

        Thread ctrl = this.controllerThread;
        if (ctrl != null && ctrl != Thread.currentThread()) {
            ctrl.interrupt();
        }
        ExecutorService pool = this.workerPool;
        if (pool != null) {
            pool.shutdownNow();
        }
        eventLog.info("TRAFFIC", reason);
    }

    private void launchWorkers(int maxWorkers) {
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        this.workerPool = pool;
        for (int i = 0; i < maxWorkers; i++) {
            final int workerIdx = i;
            pool.submit(() -> workerLoop(workerIdx));
        }
    }

    private void workerLoop(int workerIdx) {
        // Stagger initial burst slightly to avoid instantaneous SYN spike on Windows loopback
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(10, 220));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        while (active.get() && !Thread.currentThread().isInterrupted()) {
            if (workerIdx >= targetUsers.get()) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }

            sendSingleRequest(targetHost, targetPort);

            // Realistic student think-time prevents Windows ephemeral port exhaustion at 500 users
            try {
                Thread.sleep(ThreadLocalRandom.current().nextInt(140, 260));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public static RequestOutcome sendSingleRequest(String host, int port) {
        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);

            int rollNum = ThreadLocalRandom.current().nextInt(1000, 9999);
            String req = "GET /api/result?roll=CS2026" + rollNum + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Connection: close\r\n\r\n";

            OutputStream out = socket.getOutputStream();
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = socket.getInputStream();
            byte[] buf = new byte[2048];
            int totalRead = 0;
            String firstChunk = "";
            int n;
            while ((n = in.read(buf)) != -1) {
                if (totalRead == 0) {
                    firstChunk = new String(buf, 0, n, StandardCharsets.US_ASCII);
                }
                totalRead += n;
            }
            double latencyMs = (System.nanoTime() - start) / 1_000_000.0;
            boolean ok = firstChunk.startsWith("HTTP/1.1 200");
            return new RequestOutcome(ok, latencyMs);
        } catch (IOException e) {
            double latencyMs = (System.nanoTime() - start) / 1_000_000.0;
            return new RequestOutcome(false, latencyMs);
        }
    }

    public record RequestOutcome(boolean success, double latencyMs) {
    }
}