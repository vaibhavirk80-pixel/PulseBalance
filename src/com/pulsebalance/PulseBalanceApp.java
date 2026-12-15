package com.pulsebalance;

import com.pulsebalance.api.ManagementServer;
import com.pulsebalance.backend.ExamBackendServer;
import com.pulsebalance.core.EventLog;
import com.pulsebalance.core.HealthChecker;
import com.pulsebalance.core.MetricsRegistry;
import com.pulsebalance.core.TcpLoadBalancer;
import com.pulsebalance.model.BackendNode;
import com.pulsebalance.sim.ArenaRunner;
import com.pulsebalance.sim.ChaosEngine;
import com.pulsebalance.sim.LoadGenerator;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public class PulseBalanceApp {
    public static final int PROXY_PORT = 8080;
    public static final int MANAGEMENT_PORT = 9090;

    public static void main(String[] args) throws Exception {
        EventLog eventLog = new EventLog();

        // Three exam-portal backends with distinct processing delays
        List<BackendNode> nodes = List.of(
                new BackendNode("srv-1", "Exam-Node-Alpha", "127.0.0.1", 9001, 25),
                new BackendNode("srv-2", "Exam-Node-Beta",  "127.0.0.1", 9002, 65),
                new BackendNode("srv-3", "Exam-Node-Gamma", "127.0.0.1", 9003, 120)
        );

        List<ExamBackendServer> backendServers = nodes.stream()
                .map(n -> new ExamBackendServer(n, eventLog))
                .toList();

        for (ExamBackendServer srv : backendServers) {
            srv.start();
        }

        MetricsRegistry metrics = new MetricsRegistry(nodes);
        metrics.start();

        HealthChecker healthChecker = new HealthChecker(nodes, eventLog);
        healthChecker.start();

        TcpLoadBalancer loadBalancer = new TcpLoadBalancer(PROXY_PORT, nodes, metrics, eventLog);
        loadBalancer.start();

        LoadGenerator loadGenerator = new LoadGenerator("127.0.0.1", PROXY_PORT, eventLog);
        ChaosEngine chaosEngine = new ChaosEngine(backendServers, metrics, eventLog);
        ArenaRunner arenaRunner = new ArenaRunner(loadBalancer, backendServers, healthChecker, eventLog);

        ManagementServer managementServer = new ManagementServer(
                MANAGEMENT_PORT,
                Path.of("web"),
                loadBalancer,
                backendServers,
                metrics,
                eventLog,
                loadGenerator,
                chaosEngine,
                arenaRunner
        );
        managementServer.start();

        System.out.println();
        System.out.println("============================================================");
        System.out.println("  PulseBalance is LIVE");
        System.out.println("  L4 TCP Proxy : 127.0.0.1:" + PROXY_PORT);
        System.out.println("  Backends     : 127.0.0.1:9001 (25ms), :9002 (65ms), :9003 (120ms)");
        System.out.println("  Dashboard UI : http://127.0.0.1:" + MANAGEMENT_PORT);
        System.out.println("  POST Token   : " + managementServer.getPerRunToken());
        System.out.println("============================================================");
        System.out.println();

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down PulseBalance...");
            loadGenerator.stop();
            chaosEngine.shutdown();
            managementServer.stop();
            loadBalancer.stop();
            healthChecker.stop();
            metrics.stop();
            for (ExamBackendServer srv : backendServers) {
                srv.shutdown();
            }
            shutdownLatch.countDown();
        }, "shutdown-hook"));

        shutdownLatch.await();
    }
}