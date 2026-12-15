package com.pulsebalance.core;

import com.pulsebalance.model.BackendNode;
import com.pulsebalance.strategy.LeastConnectionsStrategy;
import com.pulsebalance.strategy.LoadBalancingStrategy;
import com.pulsebalance.strategy.RoundRobinStrategy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class TcpLoadBalancer {
    private static final int CONNECT_TIMEOUT_MS = 800;
    private static final int SOCKET_TIMEOUT_MS = 8000;
    private static final int BUFFER_SIZE = 8192;

    private static final byte[] SERVICE_UNAVAILABLE_RESPONSE = (
            "HTTP/1.1 503 Service Unavailable\r\n" +
            "Content-Type: application/json\r\n" +
            "Connection: close\r\n" +
            "Content-Length: 69\r\n\r\n" +
            "{\"error\":\"503 Service Unavailable\",\"message\":\"No healthy backends\"}"
    ).getBytes(StandardCharsets.UTF_8);

    private final int listenPort;
    private final List<BackendNode> backends;
    private final MetricsRegistry metrics;
    private final EventLog eventLog;

    private final RoundRobinStrategy roundRobin = new RoundRobinStrategy();
    private final LeastConnectionsStrategy leastConnections = new LeastConnectionsStrategy();
    private final AtomicReference<LoadBalancingStrategy> activeStrategy = new AtomicReference<>(roundRobin);

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile ServerSocket serverSocket;

    public TcpLoadBalancer(int listenPort, List<BackendNode> backends,
                           MetricsRegistry metrics, EventLog eventLog) {
        this.listenPort = listenPort;
        this.backends = backends;
        this.metrics = metrics;
        this.eventLog = eventLog;
    }

    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", listenPort), 1024);
        this.serverSocket = ss;

        Thread.ofVirtual().name("l4-acceptor-" + listenPort).start(this::acceptLoop);
        eventLog.info("SYSTEM", "Layer-4 TCP proxy listening on port " + listenPort
                + " using " + activeStrategy.get().name());
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ServerSocket ss = this.serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        virtualExecutor.shutdownNow();
        eventLog.info("SYSTEM", "Layer-4 TCP proxy stopped");
    }

    public String getAlgorithmName() {
        return activeStrategy.get().name();
    }

    public boolean switchAlgorithm(String name) {
        if ("ROUND_ROBIN".equalsIgnoreCase(name)) {
            activeStrategy.set(roundRobin);
            eventLog.info("SYSTEM", "Switched balancing strategy to ROUND_ROBIN");
            return true;
        }
        if ("LEAST_CONNECTIONS".equalsIgnoreCase(name)) {
            activeStrategy.set(leastConnections);
            eventLog.info("SYSTEM", "Switched balancing strategy to LEAST_CONNECTIONS");
            return true;
        }
        return false;
    }

    public int getListenPort() {
        return listenPort;
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                virtualExecutor.submit(() -> handleConnection(clientSocket));
            } catch (IOException e) {
                if (running.get()) {
                    eventLog.warn("PROXY", "Accept loop error: " + e.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket clientSocket) {
        long startNanos = System.nanoTime();
        metrics.incrementActiveConnections();

        BackendNode chosen = null;
        Socket backendSocket = null;
        boolean countedBackendActive = false;

        try {
            clientSocket.setTcpNoDelay(true);
            clientSocket.setSoTimeout(SOCKET_TIMEOUT_MS);

            // Connect with failover retry across healthy backends
            Set<String> tried = new HashSet<>();
            int attempts = 0;

            while (true) {
                List<BackendNode> candidates = getHealthyCandidates(tried);
                if (candidates.isEmpty()) {
                    break;
                }
                LoadBalancingStrategy strategy = activeStrategy.get();
                BackendNode candidate = strategy.select(candidates);
                if (candidate == null) {
                    break;
                }
                tried.add(candidate.getId());
                attempts++;

                Socket attemptSock = new Socket();
                try {
                    attemptSock.setTcpNoDelay(true);
                    attemptSock.setSoTimeout(SOCKET_TIMEOUT_MS);
                    attemptSock.connect(
                            new InetSocketAddress(candidate.getHost(), candidate.getPort()),
                            CONNECT_TIMEOUT_MS
                    );
                    chosen = candidate;
                    backendSocket = attemptSock;
                    if (attempts > 1) {
                        metrics.recordRetry();
                    }
                    break;
                } catch (IOException connectEx) {
                    closeQuietly(attemptSock);
                    candidate.recordFailure();
                    if (attempts == 1) {
                        eventLog.warn("FAILOVER",
                                "Connect to " + candidate.getName() + " (:" + candidate.getPort()
                                        + ") failed; retrying another healthy backend");
                    }
                }
            }

            if (backendSocket == null || chosen == null) {
                metrics.recordFailure();
                write503(clientSocket);
                eventLog.error("PROXY", "All backend connection attempts failed -> returned 503");
                return;
            }

            chosen.incrementActiveConnections();
            countedBackendActive = true;

            relayBidirectional(clientSocket, backendSocket);

            double latencyMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            chosen.recordSuccess(latencyMs);
            metrics.recordSuccess(chosen.getId(), latencyMs);

        } catch (Exception e) {
            metrics.recordFailure();
            if (chosen != null) {
                chosen.recordFailure();
            }
        } finally {
            if (countedBackendActive && chosen != null) {
                chosen.decrementActiveConnections();
            }
            closeQuietly(backendSocket);
            closeQuietly(clientSocket);
            metrics.decrementActiveConnections();
        }
    }

    private List<BackendNode> getHealthyCandidates(Set<String> excludedIds) {
        List<BackendNode> list = new ArrayList<>(backends.size());
        for (BackendNode node : backends) {
            if (node.isHealthy() && !excludedIds.contains(node.getId())) {
                list.add(node);
            }
        }
        return list;
    }

    /**
     * Pure Layer-4 bidirectional TCP byte relay (zero HTTP parsing).
     */
    private void relayBidirectional(Socket client, Socket backend) throws IOException {
        CountDownLatch clientToBackendDone = new CountDownLatch(1);
        CountDownLatch backendToClientDone = new CountDownLatch(1);

        // Client -> Backend
        virtualExecutor.submit(() -> {
            try {
                copyStream(client.getInputStream(), backend.getOutputStream());
                shutdownOutputQuietly(backend);
            } catch (IOException ignored) {
            } finally {
                clientToBackendDone.countDown();
            }
        });

        // Backend -> Client (runs on current virtual thread)
        try {
            copyStream(backend.getInputStream(), client.getOutputStream());
            shutdownOutputQuietly(client);
        } finally {
            backendToClientDone.countDown();
        }

        // Give client FIN a brief moment to complete cleanly after backend closes
        try {
            clientToBackendDone.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            out.flush();
        }
    }

    private static void write503(Socket client) {
        try {
            OutputStream out = client.getOutputStream();
            out.write(SERVICE_UNAVAILABLE_RESPONSE);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static void shutdownOutputQuietly(Socket socket) {
        try {
            if (!socket.isClosed() && !socket.isOutputShutdown()) {
                socket.shutdownOutput();
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}