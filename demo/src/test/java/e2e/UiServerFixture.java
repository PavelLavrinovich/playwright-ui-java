package e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipFile;

/**
 * Spawns {@code dev.playwrightui.Main} as a subprocess for contract/e2e tests
 * and exposes the HTTP + WebSocket test-server protocol without a browser.
 *
 * <p>Working directory must be the demo project root (surefire's basedir).
 * Classpath is the surefire test classpath so the child can discover/run the
 * {@code demo} Playwright tests compiled into {@code target/test-classes}.
 */
final class UiServerFixture implements AutoCloseable {

    final Path projectRoot;
    final int httpPort;
    final String wsUrl;
    private final Process process;
    private final List<String> serverLog;
    private final HttpClient http;
    private WebSocket ws;
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<Integer, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
    private final StringBuilder wsPartial = new StringBuilder();

    private UiServerFixture(Path projectRoot, int httpPort, String wsUrl, Process process,
                            HttpClient http, List<String> serverLog) {
        this.projectRoot = projectRoot;
        this.httpPort = httpPort;
        this.wsUrl = wsUrl;
        this.process = process;
        this.http = http;
        this.serverLog = serverLog;
    }

    /** Starts Main with {@code --no-auto-compile} and {@code PWUI_TRACE_MODE=on}. */
    static UiServerFixture start() throws Exception {
        return start(true);
    }

    /**
     * @param noAutoCompile when true, pass {@code --no-auto-compile} (TASK5);
     *                      false keeps auto-compile so compile errors can surface
     *                      as {@code onError} report events
     */
    static UiServerFixture start(boolean noAutoCompile) throws Exception {
        return start(noAutoCompile, "demo", "on");
    }

    static UiServerFixture start(boolean noAutoCompile, String testPackage, String traceMode)
            throws Exception {
        return start(noAutoCompile, testPackage, traceMode, Map.of());
    }

    static UiServerFixture start(boolean noAutoCompile, String testPackage, String traceMode,
                                 Map<String, String> environment) throws Exception {
        return start(noAutoCompile, testPackage, traceMode, environment, List.of());
    }

    static UiServerFixture start(boolean noAutoCompile, String testPackage, String traceMode,
                                 Map<String, String> environment, List<String> extraArgs) throws Exception {
        Path projectRoot = Paths.get("").toAbsolutePath().normalize();
        Path testClasses = projectRoot.resolve("target/test-classes")
                .resolve(testPackage.replace('.', '/'));
        if (!java.nio.file.Files.isDirectory(testClasses))
            throw new IllegalStateException(
                    "tests are not compiled: " + testClasses + " (run mvn test-compile first)");

        int port = freePort();
        List<String> cmd = new ArrayList<>(List.of(
                javaBin(), "-cp", testClasspath(),
                "dev.playwrightui.Main",
                "--package", testPackage,
                "--no-open",
                "--port", String.valueOf(port)));
        if (noAutoCompile) cmd.add("--no-auto-compile");
        cmd.addAll(extraArgs);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectRoot.toFile());
        pb.environment().put("PWUI_TRACE_MODE", traceMode);
        pb.environment().putAll(environment);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        List<String> log = new CopyOnWriteArrayList<>();
        drainAsync(process.getInputStream(), log);

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        try {
            waitUntilListening(process, port);
            String wsUrl = discoverWsUrl(http, port);
            UiServerFixture fixture =
                    new UiServerFixture(projectRoot, port, wsUrl, process, http, log);
            fixture.connectWs();
            return fixture;
        } catch (Exception e) {
            process.destroyForcibly();
            throw new IllegalStateException("Main startup failed; log=" + log, e);
        }
    }

    // ---------------- HTTP ----------------

    HttpResponse<byte[]> get(String pathAndQuery) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl() + pathAndQuery))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<String> getFollowingRedirects(String pathAndQuery)
            throws IOException, InterruptedException {
        HttpClient follow = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl() + pathAndQuery))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        return follow.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    String baseUrl() {
        return "http://127.0.0.1:" + httpPort;
    }

    // ---------------- WS protocol ----------------

    /** Sends a request and waits for its {@code {id, result|error}} reply. */
    JsonObject call(String method, JsonObject params, long timeoutSeconds) throws Exception {
        int id = nextId.getAndIncrement();
        CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        pending.put(id, reply);
        JsonObject msg = new JsonObject();
        msg.addProperty("id", id);
        msg.addProperty("method", method);
        if (params != null) msg.add("params", params);
        ws.sendText(msg.toString(), true);
        try {
            return reply.get(timeoutSeconds, TimeUnit.SECONDS);
        } finally {
            pending.remove(id);
        }
    }

    JsonObject call(String method) throws Exception {
        return call(method, null, 30);
    }

    /**
     * Collects {@code report} teleReporter events until {@code method} is seen,
     * plus everything that arrives before it. Polls up to {@code timeoutSeconds}.
     */
    List<JsonObject> collectReportEvents(String untilMethod, long timeoutSeconds)
            throws InterruptedException {
        List<JsonObject> collected = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            long waitMs = Math.max(50, (deadline - System.nanoTime()) / 1_000_000);
            JsonObject ev = events.poll(waitMs, TimeUnit.MILLISECONDS);
            if (ev == null) continue;
            collected.add(ev);
            String m = ev.has("method") ? ev.get("method").getAsString() : "";
            if ("report".equals(m)) {
                JsonObject params = ev.getAsJsonObject("params");
                String inner = params.has("method") ? params.get("method").getAsString() : "";
                if (untilMethod.equals(inner)) return collected;
            } else if (untilMethod.equals(m)) {
                return collected;
            }
        }
        return collected;
    }

    /** All live report events currently queued (non-blocking drain). */
    List<JsonObject> drainEvents() {
        List<JsonObject> out = new ArrayList<>();
        events.drainTo(out);
        return out;
    }

    static List<JsonObject> teleEvents(List<JsonObject> wrappers) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject w : wrappers) {
            if (w.has("method") && "report".equals(w.get("method").getAsString())
                    && w.has("params") && w.get("params").isJsonObject()) {
                out.add(w.getAsJsonObject("params"));
            }
        }
        return out;
    }

    // ---------------- zip / traces ----------------

    /** True when the zip contains a {@code trace.trace} entry (Playwright trace). */
    static boolean zipHasTraceEntry(byte[] zipBytes) throws IOException {
        return zipEntry(zipBytes, "trace.trace") != null;
    }

    static byte[] zipEntry(byte[] zipBytes, String entryName) throws IOException {
        Path tmp = java.nio.file.Files.createTempFile("pwui-e2e", ".zip");
        try {
            java.nio.file.Files.write(tmp, zipBytes);
            try (ZipFile zip = new ZipFile(tmp.toFile())) {
                var entry = zip.getEntry(entryName);
                if (entry == null) return null;
                try (InputStream input = zip.getInputStream(entry)) {
                    return input.readAllBytes();
                }
            }
        } finally {
            java.nio.file.Files.deleteIfExists(tmp);
        }
    }

    // ---------------- lifecycle ----------------

    @Override
    public void close() {
        try {
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
                } catch (Exception ignored) {
                }
            }
        } finally {
            killTree(process);
        }
    }

    List<String> serverLog() {
        return serverLog;
    }

    // ---------------- internals ----------------

    private void connectWs() throws Exception {
        WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.request(1);
            }

            @Override
            public java.util.concurrent.CompletionStage<?> onText(
                    WebSocket webSocket, CharSequence data, boolean last) {
                synchronized (wsPartial) {
                    wsPartial.append(data);
                    if (last) {
                        String text = wsPartial.toString();
                        wsPartial.setLength(0);
                        JsonObject json = JsonParser.parseString(text).getAsJsonObject();
                        if (json.has("id") && !json.has("method")) {
                            CompletableFuture<JsonObject> f = pending.get(json.get("id").getAsInt());
                            if (f != null) f.complete(json);
                        } else {
                            events.add(json);
                        }
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                serverLog.add("WS_ERROR " + error);
            }
        };
        ws = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(wsUrl), listener)
                .get(10, TimeUnit.SECONDS);
    }

    private static void waitUntilListening(Process process, int port) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("Main exited early; log tail:\n" + tail(process));
            }
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException notYet) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("Main did not open port " + port + " in 30s; log tail:\n"
                + tail(process));
    }

    private static String tail(Process process) {
        // best-effort: the drain thread owns the stream; just report liveness
        return process.isAlive() ? "(process alive, no port)" : "(process dead)";
    }

    private static String discoverWsUrl(HttpClient http, int port)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 302 && resp.statusCode() != 301)
            throw new IllegalStateException("GET / expected redirect, got " + resp.statusCode());
        String location = resp.headers().firstValue("Location")
                .orElseThrow(() -> new IllegalStateException("redirect without Location"));
        // Location: /trace/uiMode.html?ws=<urlencoded>&pathSeparator=...
        int ws = location.indexOf("ws=");
        if (ws < 0) throw new IllegalStateException("no ws= in Location: " + location);
        String rest = location.substring(ws + 3);
        int amp = rest.indexOf('&');
        String encoded = amp >= 0 ? rest.substring(0, amp) : rest;
        return java.net.URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    }

    private static void drainAsync(InputStream in, List<String> log) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log.add(line);
                }
            } catch (IOException ignored) {
            }
        }, "pwui-e2e-log");
        t.setDaemon(true);
        t.start();
    }

    private static String testClasspath() {
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isBlank()) cp = System.getProperty("java.class.path");
        if (cp == null || cp.isBlank())
            throw new IllegalStateException("cannot resolve test classpath");
        return cp;
    }

    private static String javaBin() {
        String home = System.getProperty("java.home");
        String exe = java.io.File.separatorChar == '\\' ? "java.exe" : "java";
        return Paths.get(home, "bin", exe).toString();
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void killTree(Process process) {
        if (process == null) return;
        if (java.io.File.separatorChar == '\\') {
            try {
                new ProcessBuilder("taskkill", "/F", "/T", "/PID", Long.toString(process.pid()))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                        .waitFor(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        process.destroy();
        try {
            if (process.isAlive() && !process.waitFor(5, TimeUnit.SECONDS))
                process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    // ---------------- JSON helpers used by tests ----------------

    /** Collects every teleReporter event of a given method from wrappers. */
    static List<JsonObject> eventsOfMethod(List<JsonObject> tele, String method) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject e : tele) {
            if (e.has("method") && method.equals(e.get("method").getAsString()))
                out.add(e);
        }
        return out;
    }

    static List<JsonObject> testCases(JsonObject onProject) {
        List<JsonObject> tests = new ArrayList<>();
        JsonArray suites = onProject.getAsJsonObject("params")
                .getAsJsonObject("project").getAsJsonArray("suites");
        for (JsonElement suite : suites)
            for (JsonElement entry : suite.getAsJsonObject().getAsJsonArray("entries"))
                tests.add(entry.getAsJsonObject());
        return tests;
    }

    /** Titles of all test entries in an {@code onProject} report event. */
    static List<String> testTitles(JsonObject onProject) {
        List<String> titles = new ArrayList<>();
        JsonArray suites = onProject.getAsJsonObject("params")
                .getAsJsonObject("project").getAsJsonArray("suites");
        for (JsonElement suiteEl : suites) {
            JsonObject suite = suiteEl.getAsJsonObject();
            for (JsonElement entry : suite.getAsJsonArray("entries")) {
                titles.add(entry.getAsJsonObject().get("title").getAsString());
            }
        }
        return titles;
    }

    /** All testIds from {@code onProject} entries (flattened). */
    static List<String> testIds(JsonObject onProject) {
        List<String> ids = new ArrayList<>();
        JsonArray suites = onProject.getAsJsonObject("params")
                .getAsJsonObject("project").getAsJsonArray("suites");
        for (JsonElement suiteEl : suites) {
            for (JsonElement entry : suiteEl.getAsJsonObject().getAsJsonArray("entries")) {
                ids.add(entry.getAsJsonObject().get("testId").getAsString());
            }
        }
        return ids;
    }
}
