package com.pulsebalance.backend;

import com.pulsebalance.core.EventLog;
import com.pulsebalance.model.BackendNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

public class ExamBackendServer {
    private static final int CLIENT_SO_TIMEOUT_MS = 4000;

    private final BackendNode node;
    private final EventLog eventLog;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Object lifecycleLock = new Object();
    private volatile ServerSocket serverSocket;

    public ExamBackendServer(BackendNode node, EventLog eventLog) {
        this.node = node;
        this.eventLog = eventLog;
    }

    public BackendNode getNode() {
        return node;
    }

    public boolean start() {
        synchronized (lifecycleLock) {
            if (node.isRunning()) {
                return false;
            }
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(node.getHost(), node.getPort()), 512);
                this.serverSocket = ss;
                node.setRunning(true);

                Thread.ofVirtual().name("backend-accept-" + node.getPort()).start(() -> acceptLoop(ss));
                eventLog.info("BACKEND", node.getName() + " listening on " + node.getHost()
                        + ":" + node.getPort() + " (delay=" + node.getProcessingDelayMs() + "ms)");
                return true;
            } catch (IOException e) {
                eventLog.error("BACKEND", "Failed to start " + node.getName()
                        + " on port " + node.getPort() + ": " + e.getMessage());
                return false;
            }
        }
    }

    /**
     * Truly closes the listening ServerSocket so TCP connections receive RST / Connection refused.
     */
    public boolean kill(String reason) {
        synchronized (lifecycleLock) {
            if (!node.isRunning()) {
                return false;
            }
            node.setRunning(false);
            ServerSocket ss = this.serverSocket;
            this.serverSocket = null;
            if (ss != null) {
                try {
                    ss.close();
                } catch (IOException ignored) {
                }
            }
            eventLog.warn("BACKEND", node.getName() + " (:" + node.getPort()
                    + ") KILLED — listening socket closed (" + reason + ")");
            return true;
        }
    }

    public boolean restore(String reason) {
        boolean started = start();
        if (started) {
            eventLog.info("BACKEND", node.getName() + " (:" + node.getPort()
                    + ") socket REOPENED (" + reason + "); awaiting 2 health probes");
        }
        return started;
    }

    public void shutdown() {
        kill("system shutdown");
        executor.shutdownNow();
    }

    private void acceptLoop(ServerSocket ss) {
        while (node.isRunning() && !ss.isClosed()) {
            try {
                Socket client = ss.accept();
                executor.submit(() -> handleClient(client));
            } catch (IOException e) {
                // Expected when kill() closes the ServerSocket
                if (node.isRunning()) {
                    eventLog.warn("BACKEND", node.getName() + " accept error: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)
            );

            String requestLine = reader.readLine();
            // HealthChecker performs a raw TCP connect/close without sending HTTP bytes
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }

            // Consume remaining HTTP headers
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // ignore header lines
            }

            // Simulate configurable backend DB/grading processing delay (+/- 15% jitter)
            int baseDelay = node.getProcessingDelayMs();
            if (baseDelay > 0) {
                int jitter = Math.max(1, baseDelay / 7);
                int actualDelay = Math.max(1, baseDelay + ThreadLocalRandom.current().nextInt(-jitter, jitter + 1));
                Thread.sleep(actualDelay);
            }

            String roll = extractRoll(requestLine);
            double cgpa = 6.5 + (Math.abs(roll.hashCode()) % 350) / 100.0;
            String body = String.format(
                    "{\"portal\":\"University Exam Results\",\"roll\":\"%s\",\"status\":\"PASS\","
                            + "\"cgpa\":%.2f,\"servedBy\":\"%s\",\"port\":%d,\"delayMs\":%d}",
                    roll, Math.min(9.95, cgpa), node.getName(), node.getPort(), baseDelay
            );
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);

            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "X-Served-By: " + node.getId() + "\r\n"
                    + "Connection: close\r\n\r\n";

            OutputStream out = socket.getOutputStream();
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Client disconnected or timed out
        }
    }

    private static String extractRoll(String requestLine) {
        int idx = requestLine.indexOf("roll=");
        if (idx < 0) {
            return "CS2026" + ThreadLocalRandom.current().nextInt(1000, 9999);
        }
        int start = idx + 5;
        int end = start;
        while (end < requestLine.length()) {
            char c = requestLine.charAt(end);
            if (c == ' ' || c == '&' || c == '\r' || c == '\n') {
                break;
            }
            end++;
        }
        String candidate = requestLine.substring(start, end).replaceAll("[^A-Za-z0-9_-]", "");
        return candidate.isEmpty() ? "CS20260001" : candidate;
    }
}