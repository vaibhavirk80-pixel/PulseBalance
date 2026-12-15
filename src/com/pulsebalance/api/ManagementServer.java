package com.pulsebalance.api;

import com.pulsebalance.backend.ExamBackendServer;
import com.pulsebalance.core.EventLog;
import com.pulsebalance.core.MetricsRegistry;
import com.pulsebalance.core.TcpLoadBalancer;
import com.pulsebalance.model.ArenaResult;
import com.pulsebalance.model.BackendNode;
import com.pulsebalance.model.EventEntry;
import com.pulsebalance.model.MetricBucket;
import com.pulsebalance.sim.ArenaRunner;
import com.pulsebalance.sim.ChaosEngine;
import com.pulsebalance.sim.LoadGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

public class ManagementServer {
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private final int port;
    private final Path webRoot;
    private final long startedAtMs;
    private final String perRunToken;

    private final TcpLoadBalancer loadBalancer;
    private final List<ExamBackendServer> backends;
    private final MetricsRegistry metrics;
    private final EventLog eventLog;
    private final LoadGenerator loadGenerator;
    private final ChaosEngine chaosEngine;
    private final ArenaRunner arenaRunner;

    private HttpServer server;

    public ManagementServer(int port, Path webRoot, TcpLoadBalancer loadBalancer,
                            List<ExamBackendServer> backends, MetricsRegistry metrics,
                            EventLog eventLog, LoadGenerator loadGenerator,
                            ChaosEngine chaosEngine, ArenaRunner arenaRunner) {
        this.port = port;
        this.webRoot = webRoot;
        this.startedAtMs = System.currentTimeMillis();
        this.perRunToken = generateToken();
        this.loadBalancer = loadBalancer;
        this.backends = backends;
        this.metrics = metrics;
        this.eventLog = eventLog;
        this.loadGenerator = loadGenerator;
        this.chaosEngine = chaosEngine;
        this.arenaRunner = arenaRunner;
    }

    public String getPerRunToken() {
        return perRunToken;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        // Dashboard assets
        server.createContext("/", this::handleStatic);

        // Read endpoints (GET)
        server.createContext("/api/status", this::handleStatus);
        server.createContext("/api/servers", this::handleServers);
        server.createContext("/api/metrics", this::handleMetrics);
        server.createContext("/api/events", this::handleEvents);
        server.createContext("/api/arena/status", this::handleArenaStatus);

        // Mutating endpoints (POST + X-Pulse-Token required)
        server.createContext("/api/algorithm", this::handleSwitchAlgorithm);
        server.createContext("/api/servers/kill", this::handleKillServer);
        server.createContext("/api/servers/restore", this::handleRestoreServer);
        server.createContext("/api/servers/delay", this::handleSetDelay);
        server.createContext("/api/load/start", this::handleStartLoad);
        server.createContext("/api/load/stop", this::handleStopLoad);
        server.createContext("/api/chaos/start", this::handleStartChaos);
        server.createContext("/api/chaos/stop", this::handleStopChaos);
        server.createContext("/api/arena/start", this::handleStartArena);

        server.start();
        eventLog.info("SYSTEM", "Management API & Dashboard bound to http://127.0.0.1:" + port);
    }

    public void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        String path = ex.getRequestURI().getPath();
        if ("/".equals(path) || "/index.html".equals(path)) {
            Path file = webRoot.resolve("index.html");
            if (!Files.exists(file)) {
                sendText(ex, 404, "text/plain", "index.html not found in " + webRoot.toAbsolutePath());
                return;
            }
            String html = Files.readString(file, StandardCharsets.UTF_8)
                    .replace("{{PULSE_TOKEN}}", perRunToken);
            sendText(ex, 200, "text/html; charset=utf-8", html);
            return;
        }
        if ("/styles.css".equals(path)) {
            serveFile(ex, webRoot.resolve("styles.css"), "text/css; charset=utf-8");
            return;
        }
        if ("/app.js".equals(path)) {
            serveFile(ex, webRoot.resolve("app.js"), "application/javascript; charset=utf-8");
            return;
        }
        sendJson(ex, 404, "{\"error\":\"Not Found\"}");
    }

    private void serveFile(HttpExchange ex, Path file, String contentType) throws IOException {
        if (!Files.exists(file)) {
            sendJson(ex, 404, "{\"error\":\"Asset not found\"}");
            return;
        }
        byte[] bytes = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "GET")) return;
        int healthy = 0;
        int running = 0;
        for (ExamBackendServer s : backends) {
            if (s.getNode().isHealthy()) healthy++;
            if (s.getNode().isRunning()) running++;
        }
        long uptimeSec = (System.currentTimeMillis() - startedAtMs) / 1000;

        String json = "{"
                + "\"proxyPort\":" + loadBalancer.getListenPort() + ","
                + "\"managementPort\":" + port + ","
                + "\"algorithm\":" + JsonUtil.quote(loadBalancer.getAlgorithmName()) + ","
                + "\"uptimeSec\":" + uptimeSec + ","
                + "\"healthyServers\":" + healthy + ","
                + "\"runningServers\":" + running + ","
                + "\"totalServers\":" + backends.size() + ","
                + "\"load\":{"
                + "\"active\":" + loadGenerator.isActive() + ","
                + "\"mode\":" + JsonUtil.quote(loadGenerator.getMode()) + ","
                + "\"targetUsers\":" + loadGenerator.getTargetUsers() + ","
                + "\"progressPct\":" + loadGenerator.getProgressPct() + ","
                + "\"stageLabel\":" + JsonUtil.quote(loadGenerator.getStageLabel())
                + "},"
                + "\"chaos\":{"
                + "\"active\":" + chaosEngine.isActive() + ","
                + "\"kills\":" + chaosEngine.getKillsCount() + ","
                + "\"restores\":" + chaosEngine.getRestoresCount() + ","
                + "\"failuresDuringChaos\":" + chaosEngine.getFailuresDuringChaos() + ","
                + "\"requestsDuringChaos\":" + chaosEngine.getRequestsDuringChaos()
                + "},"
                + "\"arenaRunning\":" + arenaRunner.isRunning()
                + "}";
        sendJson(ex, 200, json);
    }

    private void handleServers(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "GET")) return;
        StringBuilder sb = new StringBuilder("{\"servers\":[");
        for (int i = 0; i < backends.size(); i++) {
            BackendNode n = backends.get(i).getNode();
            if (i > 0) sb.append(',');
            sb.append('{')
                    .append("\"id\":").append(JsonUtil.quote(n.getId())).append(',')
                    .append("\"name\":").append(JsonUtil.quote(n.getName())).append(',')
                    .append("\"host\":").append(JsonUtil.quote(n.getHost())).append(',')
                    .append("\"port\":").append(n.getPort()).append(',')
                    .append("\"healthy\":").append(n.isHealthy()).append(',')
                    .append("\"running\":").append(n.isRunning()).append(',')
                    .append("\"activeConnections\":").append(n.getActiveConnections()).append(',')
                    .append("\"requestsServed\":").append(n.getRequestsServed()).append(',')
                    .append("\"failedRequests\":").append(n.getFailedRequests()).append(',')
                    .append("\"avgLatencyMs\":").append(round2(n.getAverageLatencyMs())).append(',')
                    .append("\"p95LatencyMs\":").append(round2(n.getP95LatencyMs())).append(',')
                    .append("\"delayMs\":").append(n.getProcessingDelayMs()).append(',')
                    .append("\"lastCheckEpochMs\":").append(n.getLastCheckEpochMs()).append(',')
                    .append("\"lastCheckStatus\":").append(JsonUtil.quote(n.getLastCheckStatus())).append(',')
                    .append("\"consecutiveFailures\":").append(n.getConsecutiveFailures()).append(',')
                    .append("\"consecutiveSuccesses\":").append(n.getConsecutiveSuccesses())
                    .append('}');
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private void handleMetrics(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "GET")) return;
        int healthy = 0;
        for (ExamBackendServer s : backends) {
            if (s.getNode().isHealthy()) healthy++;
        }
        List<MetricBucket> history = metrics.getHistory();

        StringBuilder sb = new StringBuilder();
        sb.append('{')
                .append("\"hasData\":").append(metrics.getTotalRequests() > 0).append(',')
                .append("\"totalRequests\":").append(metrics.getTotalRequests()).append(',')
                .append("\"requestsPerSec\":").append(metrics.getCurrentRps()).append(',')
                .append("\"activeConnections\":").append(metrics.getActiveConnections()).append(',')
                .append("\"healthyServers\":").append(healthy).append(',')
                .append("\"totalServers\":").append(backends.size()).append(',')
                .append("\"totalFailures\":").append(metrics.getTotalFailures()).append(',')
                .append("\"totalRetries\":").append(metrics.getTotalRetries()).append(',')
                .append("\"avgLatencyMs\":").append(metrics.getGlobalAvgLatencyMs()).append(',')
                .append("\"p95LatencyMs\":").append(metrics.getGlobalP95LatencyMs()).append(',')
                .append("\"history\":[");

        for (int i = 0; i < history.size(); i++) {
            MetricBucket b = history.get(i);
            if (i > 0) sb.append(',');
            sb.append('{')
                    .append("\"timestampMs\":").append(b.timestampMs()).append(',')
                    .append("\"rps\":").append(b.requests()).append(',')
                    .append("\"failures\":").append(b.failures()).append(',')
                    .append("\"avgLatencyMs\":").append(b.avgLatencyMs()).append(',')
                    .append("\"p95LatencyMs\":").append(b.p95LatencyMs()).append(',')
                    .append("\"errorRatePct\":").append(b.errorRatePct()).append(',')
                    .append("\"perServer\":{");
            int j = 0;
            for (Map.Entry<String, Long> e : b.perServerRequests().entrySet()) {
                if (j++ > 0) sb.append(',');
                sb.append(JsonUtil.quote(e.getKey())).append(':').append(e.getValue());
            }
            sb.append("}}");
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "GET")) return;
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        String level = params.getOrDefault("level", "ALL");
        String category = params.getOrDefault("category", "ALL");
        String q = params.getOrDefault("q", "");
        int limit = parseIntOrDefault(params.get("limit"), 150);

        List<EventEntry> list = eventLog.query(level, category, q, limit);
        StringBuilder sb = new StringBuilder("{\"events\":[");
        for (int i = 0; i < list.size(); i++) {
            EventEntry e = list.get(i);
            if (i > 0) sb.append(',');
            sb.append('{')
                    .append("\"id\":").append(e.id()).append(',')
                    .append("\"timestampMs\":").append(e.timestampMs()).append(',')
                    .append("\"level\":").append(JsonUtil.quote(e.level())).append(',')
                    .append("\"category\":").append(JsonUtil.quote(e.category())).append(',')
                    .append("\"message\":").append(JsonUtil.quote(e.message()))
                    .append('}');
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private void handleArenaStatus(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "GET")) return;
        ArenaResult res = arenaRunner.getLastResult();
        StringBuilder sb = new StringBuilder();
        sb.append('{')
                .append("\"running\":").append(arenaRunner.isRunning()).append(',')
                .append("\"phase\":").append(JsonUtil.quote(arenaRunner.getPhase())).append(',')
                .append("\"progressPct\":").append(arenaRunner.getProgressPct()).append(',');
        if (res == null) {
            sb.append("\"result\":null");
        } else {
            sb.append("\"result\":{")
                    .append("\"completedAtMs\":").append(res.completedAtMs()).append(',')
                    .append("\"concurrentUsers\":").append(res.concurrentUsers()).append(',')
                    .append("\"durationPerAlgoSec\":").append(res.durationPerAlgoSec()).append(',')
                    .append("\"winner\":").append(JsonUtil.quote(res.winner())).append(',')
                    .append("\"verdict\":").append(JsonUtil.quote(res.verdict())).append(',')
                    .append("\"roundRobin\":").append(serializeAlgoStats(res.roundRobin())).append(',')
                    .append("\"leastConnections\":").append(serializeAlgoStats(res.leastConnections()))
                    .append('}');
        }
        sb.append('}');
        sendJson(ex, 200, sb.toString());
    }

    private void handleSwitchAlgorithm(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        String algo = body.get("algorithm");
        if (algo == null || (!"ROUND_ROBIN".equalsIgnoreCase(algo) && !"LEAST_CONNECTIONS".equalsIgnoreCase(algo))) {
            sendJson(ex, 400, "{\"error\":\"Invalid algorithm. Allowed: ROUND_ROBIN, LEAST_CONNECTIONS\"}");
            return;
        }
        if (arenaRunner.isRunning()) {
            sendJson(ex, 409, "{\"error\":\"Cannot switch algorithm while Algorithm Arena is running\"}");
            return;
        }
        loadBalancer.switchAlgorithm(algo);
        sendJson(ex, 200, "{\"ok\":true,\"algorithm\":" + JsonUtil.quote(loadBalancer.getAlgorithmName()) + "}");
    }

    private void handleKillServer(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        ExamBackendServer srv = findBackend(body.get("id"));
        if (srv == null) {
            sendJson(ex, 400, "{\"error\":\"Unknown or missing server id\"}");
            return;
        }
        boolean killed = srv.kill("operator request");
        sendJson(ex, 200, "{\"ok\":true,\"id\":" + JsonUtil.quote(srv.getNode().getId())
                + ",\"killed\":" + killed + "}");
    }

    private void handleRestoreServer(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        ExamBackendServer srv = findBackend(body.get("id"));
        if (srv == null) {
            sendJson(ex, 400, "{\"error\":\"Unknown or missing server id\"}");
            return;
        }
        boolean restored = srv.restore("operator request");
        sendJson(ex, 200, "{\"ok\":true,\"id\":" + JsonUtil.quote(srv.getNode().getId())
                + ",\"restored\":" + restored + "}");
    }

    private void handleSetDelay(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        ExamBackendServer srv = findBackend(body.get("id"));
        if (srv == null) {
            sendJson(ex, 400, "{\"error\":\"Unknown or missing server id\"}");
            return;
        }
        int delayMs = parseIntOrDefault(body.get("delayMs"), -1);
        if (delayMs < 0 || delayMs > 3000) {
            sendJson(ex, 400, "{\"error\":\"delayMs must be between 0 and 3000\"}");
            return;
        }
        srv.getNode().setProcessingDelayMs(delayMs);
        eventLog.info("BACKEND", srv.getNode().getName() + " processing delay set to " + delayMs + "ms");
        sendJson(ex, 200, "{\"ok\":true,\"id\":" + JsonUtil.quote(srv.getNode().getId())
                + ",\"delayMs\":" + delayMs + "}");
    }

    private void handleStartLoad(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        if (arenaRunner.isRunning()) {
            sendJson(ex, 409, "{\"error\":\"Algorithm Arena is currently running\"}");
            return;
        }
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        String mode = body.getOrDefault("mode", "RESULT_DAY_RUSH");

        boolean started;
        if ("RESULT_DAY_RUSH".equalsIgnoreCase(mode)) {
            started = loadGenerator.startResultDayRush();
        } else if ("CUSTOM".equalsIgnoreCase(mode)) {
            int users = parseIntOrDefault(body.get("users"), -1);
            int durationSec = parseIntOrDefault(body.get("durationSec"), 20);
            if (users < 1 || users > 500 || durationSec < 3 || durationSec > 120) {
                sendJson(ex, 400, "{\"error\":\"users must be 1..500 and durationSec must be 3..120\"}");
                return;
            }
            started = loadGenerator.startCustomLoad(users, durationSec);
        } else {
            sendJson(ex, 400, "{\"error\":\"Invalid mode. Allowed: RESULT_DAY_RUSH, CUSTOM\"}");
            return;
        }

        if (!started) {
            sendJson(ex, 409, "{\"error\":\"Load generator is already running\"}");
            return;
        }
        sendJson(ex, 200, "{\"ok\":true,\"mode\":" + JsonUtil.quote(loadGenerator.getMode()) + "}");
    }

    private void handleStopLoad(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        boolean stopped = loadGenerator.stop();
        sendJson(ex, 200, "{\"ok\":true,\"stopped\":" + stopped + "}");
    }

    private void handleStartChaos(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        if (arenaRunner.isRunning()) {
            sendJson(ex, 409, "{\"error\":\"Cannot start Chaos Mode while Algorithm Arena is running\"}");
            return;
        }
        if (!chaosEngine.start()) {
            sendJson(ex, 409, "{\"error\":\"Chaos Mode is already active\"}");
            return;
        }
        sendJson(ex, 200, "{\"ok\":true,\"active\":true}");
    }

    private void handleStopChaos(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        boolean stopped = chaosEngine.stop();
        sendJson(ex, 200, "{\"ok\":true,\"stopped\":" + stopped
                + ",\"failuresDuringChaos\":" + chaosEngine.getFailuresDuringChaos() + "}");
    }

    private void handleStartArena(HttpExchange ex) throws IOException {
        if (!requireAuthenticatedPost(ex)) return;
        if (loadGenerator.isActive() || chaosEngine.isActive()) {
            sendJson(ex, 409, "{\"error\":\"Stop active load and Chaos Mode before running Algorithm Arena\"}");
            return;
        }
        Map<String, String> body = JsonUtil.parseFlatObject(readBody(ex));
        int users = parseIntOrDefault(body.get("users"), 80);
        int durationSec = parseIntOrDefault(body.get("durationSec"), 6);
        if (users < 10 || users > 250 || durationSec < 3 || durationSec > 20) {
            sendJson(ex, 400, "{\"error\":\"users must be 10..250 and durationSec must be 3..20\"}");
            return;
        }
        if (!arenaRunner.startBenchmark(users, durationSec)) {
            sendJson(ex, 409, "{\"error\":\"Algorithm Arena is already running\"}");
            return;
        }
        sendJson(ex, 200, "{\"ok\":true,\"running\":true}");
    }

    private boolean requireMethod(HttpExchange ex, String method) throws IOException {
        if (!method.equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"error\":\"Method Not Allowed\"}");
            return false;
        }
        return true;
    }

    private boolean requireAuthenticatedPost(HttpExchange ex) throws IOException {
        if (!requireMethod(ex, "POST")) return false;
        String supplied = ex.getRequestHeaders().getFirst("X-Pulse-Token");
        if (supplied == null || !constantTimeEquals(perRunToken, supplied.trim())) {
            sendJson(ex, 401, "{\"error\":\"Missing or invalid X-Pulse-Token\"}");
            return false;
        }
        return true;
    }

    private String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            return new String(in.readNBytes(MAX_BODY_BYTES), StandardCharsets.UTF_8);
        }
    }

    private ExamBackendServer findBackend(String id) {
        if (id == null || id.isBlank()) return null;
        for (ExamBackendServer s : backends) {
            if (s.getNode().getId().equalsIgnoreCase(id.trim())) return s;
        }
        return null;
    }

    private static String serializeAlgoStats(ArenaResult.AlgorithmStats s) {
        StringBuilder sb = new StringBuilder();
        sb.append('{')
                .append("\"algorithm\":").append(JsonUtil.quote(s.algorithm())).append(',')
                .append("\"totalRequests\":").append(s.totalRequests()).append(',')
                .append("\"throughputRps\":").append(s.throughputRps()).append(',')
                .append("\"avgLatencyMs\":").append(s.avgLatencyMs()).append(',')
                .append("\"p95LatencyMs\":").append(s.p95LatencyMs()).append(',')
                .append("\"errorCount\":").append(s.errorCount()).append(',')
                .append("\"errorRatePct\":").append(s.errorRatePct()).append(',')
                .append("\"distribution\":{");
        int i = 0;
        for (Map.Entry<String, Long> e : s.distribution().entrySet()) {
            if (i++ > 0) sb.append(',');
            sb.append(JsonUtil.quote(e.getKey())).append(':').append(e.getValue());
        }
        sb.append("}}");
        return sb.toString();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                );
            }
        }
        return map;
    }

    private static int parseIntOrDefault(String s, int fallback) {
        if (s == null || s.isBlank()) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        sendText(ex, status, "application/json; charset=utf-8", json);
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}