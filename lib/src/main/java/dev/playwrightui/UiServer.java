package dev.playwrightui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.playwrightui.MiniWebSocketServer.Connection;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The UI Mode server: serves the bundled frontend, speaks the Playwright
 * test-server protocol over WebSocket, delegates discovery/execution to a
 * child JVM (RunnerMain) so the project's test classpath is always fresh.
 *
 * Child JVM line protocol: stdout lines prefixed with "PWUI " carry
 * teleReporter JsonEvents; a final {"method":"__done"} carries the status.
 */
public class UiServer {
    static final String EVENT_PREFIX = "PWUI ";

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html; charset=utf-8");
        MIME.put("js", "text/javascript");
        MIME.put("css", "text/css");
        MIME.put("svg", "image/svg+xml");
        MIME.put("ttf", "font/ttf");
        MIME.put("webmanifest", "application/manifest+json");
        MIME.put("zip", "application/zip");
        MIME.put("java", "text/plain; charset=utf-8");
        MIME.put("txt", "text/plain");
        MIME.put("json", "application/json");
    }

    private final Path projectRoot;
    private final Path viewerDir;
    private final String testsPackage;
    private final String openCmd;
    private final boolean autoCompile;
    private final SourceRoots sourceRoots;
    private final List<Connection> clients = new CopyOnWriteArrayList<>();
    private final Map<String, JsonObject> runtimeTests = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Process runningChild;
    private volatile boolean openCmdWarned;
    /**
     * stopTests was requested: the child-reading thread stops forwarding
     * events, finalizes open tests as interrupted and answers "interrupted".
     * Reset at the start of every listTests/runTests.
     */
    private volatile boolean stopRequested;
    /** Serializes list/run so two requests never compile (or spawn children) at once. */
    private final java.util.concurrent.ExecutorService worker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "pwui-worker");
                t.setDaemon(true);
                return t;
            });

    public UiServer(Path projectRoot, Path viewerDir, String testsPackage) {
        this(projectRoot, viewerDir, testsPackage, "", true);
    }

    public UiServer(Path projectRoot, Path viewerDir, String testsPackage, String openCmd) {
        this(projectRoot, viewerDir, testsPackage, openCmd, true);
    }

    public UiServer(Path projectRoot, Path viewerDir, String testsPackage, String openCmd,
                    boolean autoCompile) {
        this(projectRoot, viewerDir, testsPackage, openCmd, autoCompile,
                SourceRoots.defaults(projectRoot));
    }

    UiServer(Path projectRoot, Path viewerDir, String testsPackage, String openCmd,
             boolean autoCompile, SourceRoots sourceRoots) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.viewerDir = viewerDir;
        this.testsPackage = testsPackage;
        this.openCmd = openCmd == null ? "" : openCmd;
        this.autoCompile = autoCompile;
        this.sourceRoots = sourceRoots;
    }

    public int start(int port) throws IOException {
        MiniWebSocketServer ws = new MiniWebSocketServer("127.0.0.1", 0,
                conn -> { clients.add(conn); System.out.println("WS client connected"); },
                this::handleWsMessage);

        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        http.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().equals("/")) {
                String wsUrl = "ws://127.0.0.1:" + ws.getPort() + "/ws";
                String location = "/trace/uiMode.html?ws=" + URLEncoder.encode(wsUrl, StandardCharsets.UTF_8)
                        + "&pathSeparator=" + URLEncoder.encode(java.io.File.separator, StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Location", location);
                exchange.sendResponseHeaders(302, -1);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        http.createContext("/trace", exchange -> {
            String rel = exchange.getRequestURI().getPath().substring("/trace".length());
            try {
                if (rel.equals("/file"))
                    serveRealFile(exchange);                       // /trace/file?path=<abs file>
                else if (rel.startsWith("/file/"))
                    serveZipEntry(exchange, rel.substring(6));     // /trace/file/<entry>?trace=...
                else
                    serveStatic(exchange, rel);
            } finally {
                exchange.close();
            }
        });
        http.start();
        startWatcher();
        return http.getAddress().getPort();
    }

    // ---------------- HTTP ----------------

    private void serveStatic(com.sun.net.httpserver.HttpExchange exchange, String rel) throws IOException {
        Path file = viewerDir.resolve(rel.substring(1)).normalize();
        if (!file.startsWith(viewerDir) || !Files.isRegularFile(file)) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        String name = file.getFileName().toString();
        String ext = name.substring(name.lastIndexOf('.') + 1);
        byte[] bytes = Files.readAllBytes(file);
        if (name.equals("sw.bundle.js")) bytes = patchServiceWorker(bytes);
        if (name.startsWith("uiMode.") && name.endsWith(".js")) bytes = patchUiModeErrors(bytes);
        exchange.getResponseHeaders().set("Content-Type", MIME.getOrDefault(ext, "application/octet-stream"));
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    /**
     * The bundled service worker answers {@code /file/<entry>} from the loaded
     * trace zip only and returns a bare 404 on a miss — so source entries a
     * trace never embedded (parameterized invocations embed none; the viewer
     * may also ask a foreign trace's zip) never reach our server. Serve
     * sw.bundle.js with that miss branch patched to fall back to the network,
     * which lets {@link #sourceFromProject} answer by path hash. Applied at
     * serve time so re-extraction of the viewer keeps the patch; if a viewer
     * upgrade moves the anchor, the file is served unmodified.
     */
    private static final String SW_MISS =
            "resourceEntry(r.slice(6));return e?new Response(e,{status:200,headers:wa(n.searchParams)})"
                    + ":new Response(null,{status:404})}";
    private static final String SW_MISS_FIXED =
            "resourceEntry(r.slice(6));return e?new Response(e,{status:200,headers:wa(n.searchParams)})"
                    + ":fetch(n)}";
    /**
     * The SW loads a trace zip for /file/ requests via the `trace` query param
     * and answers 500 {"error":"trace parameter is missing"} when it is absent
     * (normal for tests without a trace under retain-on-failure, and for the
     * Source tab of a test whose attachment is not there yet). Route such
     * requests to the network: the server resolves source entries by path hash.
     */
    private static final String SW_FILE_NO_TRACE =
            "||r.startsWith(`/file/`)){if(!a)return new Response("
                    + "`Sub-resource without a client`,{status:500});";
    // `n` (URL), not the request/event object: inside this block `e` and `t`
    // are shadowed by `let{errorResponse:e,loadedTrace:t}` → TDZ ReferenceError
    private static final String SW_FILE_NO_TRACE_FIXED =
            "||r.startsWith(`/file/`)){if(!n.searchParams.get(`trace`))return fetch(n);"
                    + "if(!a)return new Response(`Sub-resource without a client`,{status:500});";
    private volatile boolean swPatchWarned;

    private byte[] patchServiceWorker(byte[] bytes) {
        String src = new String(bytes, StandardCharsets.UTF_8);
        if (!src.contains(SW_FILE_NO_TRACE_FIXED)) {
            if (src.contains(SW_FILE_NO_TRACE)) {
                src = src.replace(SW_FILE_NO_TRACE, SW_FILE_NO_TRACE_FIXED);
            } else if (!swPatchWarned) {
                swPatchWarned = true;
                System.err.println("pwui: sw.bundle.js no-trace branch not found; "
                        + "source requests without trace param may 500");
            }
        }
        if (!src.contains(SW_MISS_FIXED)) {
            if (src.contains(SW_MISS)) {
                src = src.replace(SW_MISS, SW_MISS_FIXED);
            } else if (!swPatchWarned) {
                swPatchWarned = true;
                System.err.println("pwui: sw.bundle.js miss-branch not found; trace source entries may 404");
            }
        }
        return src.getBytes(StandardCharsets.UTF_8);
    }

    private static final String UI_TRACE_ERRORS =
            "V(n.path,t.startTime.getTime()).then(e=>c({model:e,isLive:!1}));return";
    private static final String UI_TRACE_ERRORS_FIXED =
            "V(n.path,t.startTime.getTime()).then(e=>(e.visibleAttachments.push(...t.attachments.filter(e=>e.name!==`trace`)),e.errorDescriptors.push(...t.errors.flatMap(t=>t.message?[{message:t.message,stack:t.location?[t.location]:void 0}]:[])),c({model:e,isLive:!1}))).catch(()=>{let e=new a(``,[]);e.visibleAttachments.push(...t.attachments.filter(e=>e.name!==`trace`)),e.errorDescriptors.push(...t.errors.flatMap(e=>e.message?[{message:e.message,stack:e.location?[e.location]:void 0}]:[])),c({model:e,isLive:!1})});return";
    private static final String UI_FALLBACK_ERRORS = "[{message:e.message}]";
    private static final String UI_FALLBACK_ERRORS_FIXED =
            "[{message:e.message,stack:e.location?[e.location]:void 0}]";
    /**
     * With no trace attachment the frontend probes the JS-runner live path
     * ({@code .playwright-artifacts-<n>/traces/<id>.json}) every 500ms — our
     * runner never writes it, each probe fails (SW 500) and the retry loop
     * never stops. Synthesize the empty model with report errors instead:
     * the probe's end state, no requests, Errors tab keeps working (matters
     * in PWUI_TRACE_MODE=off, where no attachment ever appears).
     */
    private static final String UI_NO_TRACE_MODEL =
            "if(!f){c(void 0);return}";
    private static final String UI_NO_TRACE_MODEL_FIXED =
            "{n=new a(``,[]);n.visibleAttachments.push(...t.attachments.filter(e=>e.name!==`trace`)),n.errorDescriptors.push(...t.errors.flatMap(x=>x.message?[{message:x.message,"
                    + "stack:x.location?[x.location]:void 0}]:[])),c({model:n,isLive:!1});return}";
    private volatile boolean uiErrorsPatchWarned;

    private byte[] patchUiModeErrors(byte[] bytes) {
        String src = new String(bytes, StandardCharsets.UTF_8);
        if (!src.contains(UI_NO_TRACE_MODEL_FIXED)) {
            if (src.contains(UI_NO_TRACE_MODEL)) {
                src = src.replace(UI_NO_TRACE_MODEL, UI_NO_TRACE_MODEL_FIXED);
            } else if (!uiErrorsPatchWarned) {
                uiErrorsPatchWarned = true;
                System.err.println("pwui: uiMode no-trace anchor not found; "
                        + "traceless tests may probe missing artifacts in a loop");
            }
        }
        if (!src.contains(UI_TRACE_ERRORS_FIXED)) {
            if (src.contains(UI_TRACE_ERRORS) && src.contains(UI_FALLBACK_ERRORS)) {
                src = src.replace(UI_TRACE_ERRORS, UI_TRACE_ERRORS_FIXED)
                        .replace(UI_FALLBACK_ERRORS, UI_FALLBACK_ERRORS_FIXED);
            } else if (!uiErrorsPatchWarned) {
                uiErrorsPatchWarned = true;
                System.err.println("pwui: uiMode errors anchors not found; report errors may not be visible");
            }
        }
        return src.getBytes(StandardCharsets.UTF_8);
    }

    private void serveRealFile(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        String requested = null;
        if (query != null) {
            for (String kv : query.split("&")) {
                if (kv.startsWith("path="))
                    requested = URLDecoder.decode(kv.substring(5), StandardCharsets.UTF_8);
            }
        }
        Path file = requested == null ? null : Paths.get(requested).normalize();
        // uiMode asks for source by project-relative location.file after a load error
        if (file != null && !file.isAbsolute())
            file = projectRoot.resolve(file).normalize();
        if (file == null || !sourceRoots.canRead(file) || !Files.isRegularFile(file)) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        String name = file.getFileName().toString();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        byte[] bytes = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", MIME.getOrDefault(ext, "application/octet-stream"));
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    /**
     * Serves an entry from inside a trace zip: the Trace Viewer requests
     * {@code /trace/file/<entry>?trace=file%3Fpath%3D<zip>} for source files
     * recorded with {@code setSources(true)}. The {@code trace} param is a
     * twice-encoded URL ({@code file?path=<urlencoded abs zip path>}; a
     * {@code timestamp} param may follow — ignored). Zip must be a real
     * {@code .zip} file inside the project root; missing zip/entry → 404.
     */
    private void serveZipEntry(com.sun.net.httpserver.HttpExchange exchange, String entry) throws IOException {
        String zipPathParam = null;
        String query = exchange.getRequestURI().getRawQuery();
        if (query != null) {
            // top-level split on '&' first: inner '&' is encoded as %26
            for (String kv : query.split("&")) {
                if (kv.startsWith("trace=")) {
                    // value decodes to file?path=<zip>&timestamp=... — path is the
                    // first "key=" after the "?" (a bare startsWith("path=") never matches);
                    // the zip path itself may be percent-encoded a second time
                    String trace = URLDecoder.decode(kv.substring(6), StandardCharsets.UTF_8);
                    int pathKey = trace.indexOf("path=");
                    if (pathKey >= 0) {
                        String rest = trace.substring(pathKey + 5);
                        int amp = rest.indexOf('&');
                        zipPathParam = URLDecoder.decode(
                                amp >= 0 ? rest.substring(0, amp) : rest, StandardCharsets.UTF_8);
                    }
                }
            }
        }
        if (zipPathParam == null || zipPathParam.isBlank()) {
            sendEntry(exchange, entry, sourceFromProject(entry));
            return;
        }
        Path zip = Paths.get(zipPathParam).normalize();
        if (!zip.startsWith(projectRoot) || !zip.toString().endsWith(".zip")
                || !Files.isRegularFile(zip)) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        // zip entry names always use '/' even on Windows
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            ZipEntry zipEntry = zipFile.getEntry(entry);
            byte[] bytes = null;
            if (zipEntry != null) {
                try (var in = zipFile.getInputStream(zipEntry)) {
                    bytes = in.readAllBytes();
                }
            } else {
                bytes = sourceFromProject(entry);
            }
            sendEntry(exchange, entry, bytes);
        }
    }

    private static void sendEntry(com.sun.net.httpserver.HttpExchange exchange, String entry,
                                  byte[] bytes) throws IOException {
        if (bytes == null) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        String ext = entry.contains(".") ? entry.substring(entry.lastIndexOf('.') + 1) : "";
        exchange.getResponseHeaders().set("Content-Type", MIME.getOrDefault(ext, "application/octet-stream"));
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    /**
     * Source entries are named {@code sha1(absolute file path)}. A trace only
     * embeds the sources its own stacks resolved — a parameterized invocation
     * records {@code files:[""]} (nothing embedded), and a request can point at
     * a zip of a different test. On a miss, resolve the hash against the
     * project's .java files: path-based hashes stay valid for the file's whole
     * life, so the current disk content is the right answer.
     */
    private byte[] sourceFromProject(String entry) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(?:src/|resources/src@)([0-9a-f]{40})(?:\\.java|\\.txt)$").matcher(entry);
        if (!m.matches()) return null;
        String hash = m.group(1);
        for (Path root : sourceRoots.allRoots()) {
            if (!Files.isDirectory(root)) continue;
            try {
                byte[] source = findJavaByPathHash(root, hash);
                if (source != null) return source;
            } catch (IOException e) {
                return null;
            }
        }
        return null;
    }

    private static final java.util.Set<String> SKIP_DIRS = java.util.Set.of(
            "target", "build", "out", ".git", ".idea", ".playwright-ui", "node_modules");

    private static byte[] findJavaByPathHash(Path dir, String hash) throws IOException {
        List<Path> children;
        try (var stream = Files.list(dir)) {
            children = stream.toList();
        }
        for (Path child : children) {
            if (Files.isDirectory(child)) {
                if (SKIP_DIRS.contains(child.getFileName().toString())) continue;
                byte[] found = findJavaByPathHash(child, hash);
                if (found != null) return found;
            } else if (child.toString().endsWith(".java") && sha1Hex(child.toString()).equals(hash)) {
                return Files.readAllBytes(child);
            }
        }
        return null;
    }

    private static String sha1Hex(String s) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------- WS protocol ----------------

    private void handleWsMessage(Connection conn, String message) {
        JsonObject msg = JsonParser.parseString(message).getAsJsonObject();
        int id = msg.get("id").getAsInt();
        String method = msg.get("method").getAsString();

        switch (method) {
            case "initialize", "ping", "watch", "resizeTerminal", "runGlobalTeardown" ->
                    reply(conn, id, null);
            case "open" -> {
                handleOpen(msg);
                reply(conn, id, null);
            }
            case "stopTests" -> {
                stopRequested = true;
                Process child = runningChild;
                if (child != null) killChild(child);
                reply(conn, id, null);
            }
            case "runGlobalSetup" -> {
                JsonObject result = new JsonObject();
                result.add("report", new JsonArray());
                result.addProperty("status", "passed");
                reply(conn, id, result);
            }
            case "checkBrowsers" -> {
                JsonObject result = new JsonObject();
                result.addProperty("hasBrowsers", true);
                reply(conn, id, result);
            }
            case "listTests" -> worker.submit(() -> listTests(conn, id));
            case "runTests" -> {
                JsonArray testIds = msg.getAsJsonObject("params").getAsJsonArray("testIds");
                List<String> ids = new ArrayList<>();
                if (testIds != null) testIds.forEach(el -> ids.add(el.getAsString()));
                worker.submit(() -> runTests(conn, id, ids));
            }
            default -> replyError(conn, id, "Unknown method: " + method);
        }
    }

    /** WS {@code open}: launch the external editor for a file inside the project root. */
    private void handleOpen(JsonObject msg) {
        JsonObject params = msg.has("params") && msg.get("params").isJsonObject()
                ? msg.getAsJsonObject("params") : null;
        JsonObject location = params != null && params.has("location")
                ? params.getAsJsonObject("location") : null;
        if (location == null || !location.has("file")) {
            System.err.println("pwui open: missing params.location.file");
            return;
        }
        String file = location.get("file").getAsString();
        int line = location.has("line") ? location.get("line").getAsInt() : 1;
        int column = location.has("column") ? location.get("column").getAsInt() : 1;

        Path target = Path.of(file).normalize();
        if (!sourceRoots.canRead(target)) {
            System.err.println("pwui open: file outside configured source roots, ignored: " + file);
            return;
        }
        if (openCmd.isEmpty()) {
            if (!openCmdWarned) {
                openCmdWarned = true;
                System.err.println("pwui open: --open-cmd is not configured, ignoring open requests");
            }
            return;
        }
        try {
            List<String> command = buildCommand(openCmd, target.toString(), line, column);
            new ProcessBuilder(command)
                    .directory(projectRoot.toFile())
                    .redirectErrorStream(true)
                    .start(); // editor outlives the server — no waitFor
        } catch (IOException e) {
            System.err.println("pwui open: failed to launch editor: " + e.getMessage());
        }
    }

    /**
     * Substitutes {@code {file}}, {@code {line}}, {@code {column}} into the
     * template. Tokenization happens BEFORE substitution (a path with spaces
     * stays one argument); double quotes group tokens, no shell involved.
     */
    static List<String> buildCommand(String template, String file, int line, int column) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (ch == '"') {
                inQuotes = !inQuotes;
            } else if (ch == ' ' && !inQuotes) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (current.length() > 0) tokens.add(current.toString());

        return tokens.stream()
                .map(t -> t.replace("{file}", file)
                        .replace("{line}", String.valueOf(line))
                        .replace("{column}", String.valueOf(column)))
                .toList();
    }

    private void listTests(Connection conn, int id) {
        stopRequested = false;
        try {
            CompileResult compile = ensureCompiled();
            if (compile != null) {
                // onConfigure first: without config the uiMode frontend crashes
                // (reads config.configFile). onError then marks the broken file.
                JsonArray report = new JsonArray();
                report.add(onConfigureEvent());
                report.add(onErrorEvent(compile.output));
                JsonObject result = new JsonObject();
                result.add("report", report);
                result.addProperty("status", "failed");
                reply(conn, id, result);
                System.err.println("pwui: compilation failed");
                System.err.println(compile.output);
                return;
            }
            JsonArray report = new JsonArray();
            String status = runChild(List.of("--list", testsPackage), report, null);
            mergeRuntimeTests(report);
            purgeOrphanTraces(report, status);
            JsonObject result = new JsonObject();
            result.add("report", report);
            result.addProperty("status", status);
            reply(conn, id, result);
        } catch (Exception e) {
            replyError(conn, id, "listTests failed: " + e);
        }
    }

    private void cacheRuntimeTests(JsonObject onProject) {
        if (!"onProject".equals(onProject.get("method").getAsString())) return;
        JsonArray suites = onProject.getAsJsonObject("params")
                .getAsJsonObject("project").getAsJsonArray("suites");
        for (JsonElement suite : suites)
            for (JsonElement entry : suite.getAsJsonObject().getAsJsonArray("entries")) {
                JsonObject test = entry.getAsJsonObject();
                String id = test.get("testId").getAsString();
                if (isRuntimeTest(id)) runtimeTests.put(id, test.deepCopy());
            }
    }

    private void mergeRuntimeTests(JsonArray report) {
        for (JsonElement event : report) {
            JsonObject onProject = event.getAsJsonObject();
            if (!"onProject".equals(onProject.get("method").getAsString())) continue;
            JsonArray suites = onProject.getAsJsonObject("params")
                    .getAsJsonObject("project").getAsJsonArray("suites");
            Set<String> placeholders = new HashSet<>();
            for (JsonElement suite : suites)
                for (JsonElement entry : suite.getAsJsonObject().getAsJsonArray("entries")) {
                    String id = entry.getAsJsonObject().get("testId").getAsString();
                    if (isDeferredMethod(id)) placeholders.add(id);
                }
            runtimeTests.keySet().removeIf(id -> !placeholders.contains(runtimeParentId(id)));
            for (JsonElement suiteElement : suites) {
                JsonObject suite = suiteElement.getAsJsonObject();
                String file = suite.getAsJsonObject("location").get("file").getAsString();
                JsonArray entries = suite.getAsJsonArray("entries");
                JsonArray merged = new JsonArray();
                for (JsonElement entry : entries) {
                    JsonObject test = entry.getAsJsonObject();
                    String id = test.get("testId").getAsString();
                    boolean expanded = isDeferredMethod(id) && runtimeTests.keySet().stream()
                            .anyMatch(runtimeId -> runtimeId.startsWith(id + "/"));
                    if (!expanded) merged.add(test);
                }
                for (JsonObject test : runtimeTests.values()) {
                    String id = test.get("testId").getAsString();
                    if (placeholders.contains(runtimeParentId(id))
                            && file.equals(test.getAsJsonObject("location").get("file").getAsString()))
                        merged.add(test.deepCopy());
                }
                suite.add("entries", merged);
            }
        }
    }

    private static boolean isRuntimeTest(String id) {
        return id.contains("/[test-template-invocation:") || id.contains("/[dynamic-");
    }

    private static boolean isDeferredMethod(String id) {
        return !isRuntimeTest(id) && (id.contains("/[test-template:") || id.contains("/[test-factory:"));
    }

    private static String runtimeParentId(String id) {
        int invocation = id.indexOf("/[test-template-invocation:");
        int dynamic = id.indexOf("/[dynamic-");
        int cut = invocation >= 0 ? invocation : dynamic;
        return cut >= 0 ? id.substring(0, cut) : id;
    }

    /**
     * Deletes latest artifacts whose uniqueId is no longer in the discovery —
     * files of renamed/deleted tests. Runs only on a successful list (a crashed child
     * would yield an empty discovery and wrongly purge everything).
     */
    private void purgeOrphanTraces(JsonArray report, String status) {
        if (!"passed".equals(status)) return;
        Set<String> alive = new HashSet<>();
        for (JsonElement ev : report) {
            JsonObject event = ev.getAsJsonObject();
            if (!"onProject".equals(event.get("method").getAsString())) continue;
            JsonArray suites = event.getAsJsonObject("params")
                    .getAsJsonObject("project").getAsJsonArray("suites");
            for (JsonElement suite : suites)
                for (JsonElement entry : suite.getAsJsonObject().getAsJsonArray("entries"))
                    alive.add(entry.getAsJsonObject().get("testId").getAsString());
        }
        TraceStore.purgeOrphans(projectRoot.resolve(TraceStore.tracesDir()), alive);
        TraceStore.purgeOrphans(projectRoot.resolve(TraceStore.screenshotsDir()), alive, ".png");
        TraceStore.purgeOrphans(projectRoot.resolve(TraceStore.videosDir()), alive, ".webm");
        TraceStore.purgeVideoRecordingOrphans(projectRoot.resolve(TraceStore.videosDir()), alive);
    }

    private void deleteLatestArtifacts(String testId) {
        TraceStore.deleteTrace(projectRoot.resolve(TraceStore.tracesDir()), testId);
        TraceStore.deleteScreenshot(projectRoot.resolve(TraceStore.screenshotsDir()), testId);
        TraceStore.deleteVideo(projectRoot.resolve(TraceStore.videosDir()), testId);
    }

    private void runTests(Connection conn, int id, List<String> testIds) {
        stopRequested = false;
        try {
            CompileResult compile = ensureCompiled();
            if (compile != null) {
                sendReportEvent(conn, onErrorEvent(compile.output));
                reply(conn, id, failStatus());
                System.err.println("pwui: compilation failed");
                System.err.println(compile.output);
                return;
            }
            Path idsFile = Files.createTempFile("pwui-ids", ".txt");
            Files.write(idsFile, testIds);
            try {
                // a run starts without stale latest artifacts: a now-passing test
                // must not inherit files from an earlier failure
                for (String testId : testIds) {
                    deleteLatestArtifacts(testId);
                    if (isDeferredMethod(testId)) {
                        runtimeTests.keySet().removeIf(runtimeId -> {
                            if (!runtimeId.startsWith(testId + "/")) return false;
                            deleteLatestArtifacts(runtimeId);
                            return true;
                        });
                    }
                }
                JsonArray report = new JsonArray();
                String status = runChild(List.of("--run", idsFile.toString(), testsPackage), report, conn);
                RunHistory.saveQuietly(projectRoot, testIds, status, report);
                // An empty change list reloads the model without triggering a watch run.
                broadcastTestFilesChanged(List.of());
                JsonObject result = new JsonObject();
                result.addProperty("status", status);
                reply(conn, id, result);
            } finally {
                Files.deleteIfExists(idsFile);
            }
        } catch (Exception e) {
            replyError(conn, id, "runTests failed: " + e);
        }
    }

    // ---------------- auto-compile (TASK5) ----------------

    /**
     * Runs {@code mvn [-o] test-compile} when autoCompile is on and the project
     * has a pom.xml. Returns null on success (or when the step is skipped),
     * or the failure result.
     */
    private CompileResult ensureCompiled() {
        if (!autoCompile) return null;
        if (!Files.isRegularFile(projectRoot.resolve("pom.xml"))) return null;
        CompileResult r = compileProject();
        return r.ok() ? null : r;
    }

    private record CompileResult(boolean ok, String output) {}

    /** Minimal onConfigure so the frontend can render a failed list (no child JVM). */
    private JsonObject onConfigureEvent() {
        JsonObject config = new JsonObject();
        config.addProperty("configFile", "");
        config.addProperty("rootDir", projectRoot.toString());
        config.addProperty("version", "1.64.0");
        config.addProperty("workers", 1);
        config.addProperty("globalTimeout", 0);
        config.addProperty("maxFailures", 0);
        config.add("metadata", new JsonObject());
        config.add("globalSetup", JsonNull.INSTANCE);
        config.add("globalTeardown", JsonNull.INSTANCE);
        config.add("shard", JsonNull.INSTANCE);
        JsonObject params = new JsonObject();
        params.add("config", config);
        JsonObject event = new JsonObject();
        event.addProperty("method", "onConfigure");
        event.add("params", params);
        return event;
    }

    /** teleReporter onError event; location parsed from maven output when possible. */
    private JsonObject onErrorEvent(String text) {
        JsonObject error = new JsonObject();
        error.addProperty("message", text);
        error.addProperty("stack", "");
        // maven: [ERROR] /C:/path/File.java:[10,5] ... → mark the file in the tree
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([^\\s\\[]+\\.java):\\[(\\d+)").matcher(text);
        if (m.find()) {
            JsonObject loc = new JsonObject();
            loc.addProperty("file", relativizeToProject(m.group(1)));
            loc.addProperty("line", Integer.parseInt(m.group(2)));
            loc.addProperty("column", 1);
            error.add("location", loc);
        }
        // no location → error is still in the list report (onError); UI shows
        // message when the file matches — without a file the tree just stays empty
        JsonObject params = new JsonObject();
        params.add("error", error);
        JsonObject event = new JsonObject();
        event.addProperty("method", "onError");
        event.add("params", params);
        return event;
    }

    /**
     * Project-relative path matching the tree's location.file (native separators —
     * on Windows the tree uses backslashes). Maven emits {@code /C:/...} on Windows.
     */
    private String relativizeToProject(String rawPath) {
        try {
            String s = rawPath.replace('\\', '/');
            if (s.length() > 2 && s.charAt(0) == '/' && s.charAt(2) == ':')
                s = s.substring(1);
            Path p = Paths.get(s.replace('/', java.io.File.separatorChar)).normalize();
            if (p.isAbsolute() && p.startsWith(projectRoot))
                return projectRoot.relativize(p).toString();
            return p.toString();
        } catch (Exception e) {
            return rawPath;
        }
    }

    private static final int COMPILE_TIMEOUT_SEC = 120;
    private static final int COMPILE_OUTPUT_LINES = 50;

    private CompileResult compileProject() {
        List<String> command = mavenCommand();
        if (command == null)
            return new CompileResult(false, "Compilation failed: mvn/mvnw not found in PATH or project root");

        command.add("-f");
        command.add(projectRoot.resolve("pom.xml").toString());
        if ("1".equals(System.getenv("PWUI_MAVEN_OFFLINE")))
            command.add("-o");
        command.add("test-compile");

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(projectRoot.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            // drain concurrently so a full pipe buffer never deadlocks waitFor
            StringBuilder output = new StringBuilder();
            Thread drainer = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    int count = 0;
                    while ((line = r.readLine()) != null) {
                        if (count++ >= COMPILE_OUTPUT_LINES) continue;
                        synchronized (output) {
                            if (output.length() > 0) output.append('\n');
                            output.append(line);
                        }
                    }
                } catch (IOException ignored) {}
            });
            drainer.setDaemon(true);
            drainer.start();

            boolean finished = proc.waitFor(COMPILE_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                drainer.join(5000);
                return new CompileResult(false,
                        "Compilation failed: timed out after " + COMPILE_TIMEOUT_SEC + "s\n"
                                + snapshot(output));
            }
            drainer.join();
            if (proc.exitValue() != 0)
                return new CompileResult(false, "Compilation failed\n" + snapshot(output));
            return new CompileResult(true, "");
        } catch (IOException e) {
            return new CompileResult(false, "Compilation failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CompileResult(false, "Compilation failed: interrupted");
        }
    }

    private static String snapshot(StringBuilder sb) {
        synchronized (sb) { return sb.toString(); }
    }

    /** mvn from PATH (mvn.cmd first on Windows), else mvnw / mvnw.cmd in the project root. */
    private List<String> mavenCommand() {
        boolean windows = java.io.File.separatorChar == '\\';
        List<String> pathCandidates = windows
                ? List.of("mvn.cmd", "mvn.exe", "mvn")
                : List.of("mvn");
        for (String exe : pathCandidates) {
            if (isOnPath(exe)) return new ArrayList<>(List.of(exe, "-q"));
        }
        List<String> wrappers = windows
                ? List.of("mvnw.cmd", "mvn.cmd", "mvnw", "mvn")
                : List.of("mvnw", "mvnw.cmd", "mvn", "mvn.cmd");
        for (String wrapper : wrappers) {
            Path p = projectRoot.resolve(wrapper);
            if (Files.isRegularFile(p)) return new ArrayList<>(List.of(p.toString(), "-q"));
        }
        return null;
    }

    private static boolean isOnPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (Files.isRegularFile(Path.of(dir, exe))) return true;
        }
        return false;
    }

    private static JsonObject failStatus() {
        JsonObject result = new JsonObject();
        result.addProperty("status", "failed");
        return result;
    }

    /**
     * Spawns the child JVM. If collect != null, report events are collected;
     * if streamTo != null, events are also streamed to the WS client (run mode).
     * Returns the status from the child's __done line — or {@code "interrupted"}
     * when the child was stopped via stopTests (then every test that got
     * onTestBegin but no onTestEnd is finalized here, in the reading thread,
     * so the UI is left without tests stuck in "running").
     */
    private String runChild(List<String> args, JsonArray collect, Connection streamTo) throws IOException, InterruptedException {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>(List.of(
                javaBin, "-cp", System.getProperty("java.class.path"),
                "dev.playwrightui.RunnerMain"));
        cmd.addAll(sourceRoots.runnerArgs());
        cmd.addAll(args);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectRoot.toFile());
        pb.environment().put("PWUI_TRACE", "on"); // activates PlaywrightUiExtension tracing
        // trace policy for the extension (default retain-on-failure lives there)
        String traceMode = System.getenv("PWUI_TRACE_MODE");
        if (traceMode != null) pb.environment().put("PWUI_TRACE_MODE", traceMode);
        String videoMode = System.getenv("PWUI_VIDEO_MODE");
        if (videoMode != null) pb.environment().put("PWUI_VIDEO_MODE", videoMode);
        // browser choice and headed mode for the extension (defaults live there)
        String browser = System.getenv("PWUI_BROWSER");
        if (browser != null) pb.environment().put("PWUI_BROWSER", browser);
        String headed = System.getenv("PWUI_HEADED");
        if (headed != null) pb.environment().put("PWUI_HEADED", headed);
        // playwright-java resolves .java stack frames to real files (and embeds
        // them into trace.zip with setSources(true)) only when this env points
        // at the project's source roots
        String srcRoots = javaSourceRoots();
        if (srcRoots != null)
            pb.environment().put("PLAYWRIGHT_JAVA_SRC", srcRoots);
        pb.redirectErrorStream(false);
        Process child = pb.start();
        runningChild = child;
        // stop raced with the spawn (arrived while compiling): the stopTests
        // handler saw runningChild == null and could not kill anything
        if (stopRequested) killChild(child);
        try {
            // drain stderr so the child never blocks
            Thread stderrDrainer = new Thread(() -> {
                try (var r = new BufferedReader(new InputStreamReader(child.getErrorStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) {
                        if (streamTo != null && !stopRequested) sendStdio(streamTo, "stderr", l + "\n");
                    }
                } catch (IOException ignored) {}
            });
            stderrDrainer.setDaemon(true);
            stderrDrainer.start();

            String status = "failed";
            // tests announced to the frontend (onTestBegin) without an onTestEnd:
            // testId → result id from onTestBegin. Touched only by this thread.
            Map<String, String> openTests = new LinkedHashMap<>();
            try (BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                String line;
                while ((line = out.readLine()) != null) {
                    if (!line.startsWith(EVENT_PREFIX))
                        continue;
                    JsonObject ev = JsonParser.parseString(line.substring(EVENT_PREFIX.length())).getAsJsonObject();
                    if (stopRequested)
                        continue; // no events after the stop — the child is being killed
                    String method = ev.get("method").getAsString();
                    if ("__done".equals(method)) {
                        status = ev.getAsJsonObject("params").get("status").getAsString();
                    } else {
                        if ("onTestBegin".equals(method))
                            openTests.put(testIdOf(ev), resultIdOf(ev));
                        else if ("onTestEnd".equals(method))
                            openTests.remove(testIdOf(ev));
                        if (collect != null) collect.add(ev);
                        if (streamTo != null) {
                            if ("onProject".equals(method)) cacheRuntimeTests(ev);
                            sendReportEvent(streamTo, ev);
                        }
                    }
                }
            }
            if (stopRequested && streamTo != null) {
                // EOF of the killed child: finalize the open tests before the
                // runTests reply so no spinner survives the stop (done here, in
                // the reading thread — the only writer of this run's events)
                for (Map.Entry<String, String> open : openTests.entrySet()) {
                    JsonObject interrupted = interruptedEndEvent(open.getKey(), open.getValue());
                    if (collect != null) collect.add(interrupted);
                    sendReportEvent(streamTo, interrupted);
                }
                openTests.clear();
            }
            child.waitFor();
            return stopRequested ? "interrupted" : status;
        } finally {
            runningChild = null;
        }
    }

    private static String testIdOf(JsonObject event) {
        return event.getAsJsonObject("params").get("testId").getAsString();
    }

    /** The {@code result.id} announced with onTestBegin, or null when absent. */
    private static String resultIdOf(JsonObject event) {
        JsonObject params = event.getAsJsonObject("params");
        if (!params.has("result") || !params.getAsJsonObject("result").has("id")) return null;
        JsonElement id = params.getAsJsonObject("result").get("id");
        return id.isJsonNull() ? null : id.getAsString();
    }

    /**
     * onTestEnd for a test the kill never let finish — mirrors the shape
     * RunnerMain sends. "interrupted" is a legal uiMode status (the JS runner
     * sends it on stop too): the spinner clears and the run is not failed.
     */
    private static JsonObject interruptedEndEvent(String testId, String resultId) {
        JsonObject test = new JsonObject();
        test.addProperty("testId", testId);
        test.addProperty("expectedStatus", "passed");
        test.addProperty("timeout", 30000);
        test.add("annotations", new JsonArray());
        JsonObject result = new JsonObject();
        if (resultId != null) result.addProperty("id", resultId);
        else result.add("id", JsonNull.INSTANCE);
        result.addProperty("duration", 0);
        result.addProperty("status", "interrupted");
        result.add("errors", new JsonArray());
        JsonObject params = new JsonObject();
        params.add("test", test);
        params.addProperty("testId", testId);
        params.add("result", result);
        JsonObject event = new JsonObject();
        event.addProperty("method", "onTestEnd");
        event.add("params", params);
        return event;
    }

    /**
     * Kills the child JVM together with its process tree so no RunnerMain
     * survives the stop and no browser is left behind.
     *
     * <p>Windows first: {@code destroy()} there is a hard TerminateProcess —
     * it runs no shutdown hooks in the child and cannot see descendants, so
     * the tree must go down while the root pid still exists ({@code taskkill
     * /F /T}). Elsewhere destroy() gives the child 5 seconds to run its
     * shutdown hook (close the browser) before destroyForcibly().
     */
    private void killChild(Process child) {
        if (java.io.File.separatorChar == '\\') {
            try {
                new ProcessBuilder("taskkill", "/F", "/T", "/PID", Long.toString(child.pid()))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                        .waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (IOException e) {
                System.err.println("pwui: taskkill failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (child.isAlive()) child.destroy();
        try {
            if (child.isAlive() && !child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                child.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    /** Existing source roots of the project for PLAYWRIGHT_JAVA_SRC, or null if none. */
    private String javaSourceRoots() {
        List<String> roots = sourceRoots.allRoots().stream()
                .filter(Files::isDirectory).map(Path::toString).toList();
        return roots.isEmpty() ? null : String.join(java.io.File.pathSeparator, roots);
    }

    private void sendReportEvent(Connection conn, JsonObject jsonEvent) {
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("method", "report");
        wrapper.add("params", jsonEvent);
        conn.send(wrapper.toString());
    }

    private void sendStdio(Connection conn, String type, String text) {
        JsonObject params = new JsonObject();
        params.addProperty("type", type);
        params.addProperty("text", text);
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("method", "stdio");
        wrapper.add("params", params);
        conn.send(wrapper.toString());
    }

    // ---------------- watch mode ----------------

    private void startWatcher() {
        Thread t = new Thread(() -> {
            try (WatchService watcher = FileSystems.getDefault().newWatchService()) {
                registerWatchRoots(watcher);
                while (true) {
                    WatchKey key = watcher.take();
                    Path dir = (Path) key.watchable();
                    List<String> changed = new ArrayList<>();
                    for (var event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                            registerWatchRoots(watcher);
                            continue;
                        }
                        Path changedFile = dir.resolve((Path) event.context());
                        if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                                && Files.isDirectory(changedFile) && isWatchPath(changedFile)) {
                            try {
                                registerDirectories(changedFile, watcher);
                            } catch (IOException e) {
                                System.err.println("pwui watch: cannot register " + changedFile + ": " + e);
                            }
                        }
                        if (changedFile.toString().endsWith(".java"))
                            changed.add(sourceRoots.location(changedFile));
                    }
                    if (!key.reset()) registerWatchRoots(watcher);
                    if (!changed.isEmpty()) {
                        runtimeTests.clear();
                        broadcastTestFilesChanged(changed);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                System.err.println("pwui watch: watcher stopped: " + e);
            }
        }, "pwui-watch");
        t.setDaemon(true);
        t.start();
    }

    private void registerWatchRoots(WatchService watcher) {
        for (Path root : sourceRoots.allRoots()) {
            try {
                Path existing = root;
                while (existing != null && !Files.isDirectory(existing)) existing = existing.getParent();
                if (existing == null) {
                    System.err.println("pwui watch: no existing parent for " + root);
                    continue;
                }
                if (existing.equals(root)) {
                    registerDirectories(root, watcher);
                } else {
                    existing.register(watcher, StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE);
                }
            } catch (IOException e) {
                System.err.println("pwui watch: cannot watch " + root + ": " + e);
            }
        }
    }

    private boolean isWatchPath(Path path) {
        for (Path root : sourceRoots.allRoots())
            if (path.startsWith(root) || root.startsWith(path)) return true;
        return false;
    }

    private static void registerDirectories(Path root, WatchService watcher) throws IOException {
        try (var paths = Files.walk(root)) {
            paths.filter(Files::isDirectory).forEach(dir -> {
                try {
                    dir.register(watcher, StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE);
                } catch (IOException e) {
                    System.err.println("pwui watch: cannot register " + dir + ": " + e);
                }
            });
        }
    }

    private void broadcastTestFilesChanged(List<String> files) {
        JsonArray arr = new JsonArray();
        files.forEach(arr::add);
        JsonObject params = new JsonObject();
        params.add("testFiles", arr);
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("method", "testFilesChanged");
        wrapper.add("params", params);
        String msg = wrapper.toString();
        for (Connection c : clients)
            if (c.isOpen()) c.send(msg);
    }

    // ---------------- replies ----------------

    private static void reply(Connection conn, int id, JsonObject result) {
        JsonObject r = new JsonObject();
        r.addProperty("id", id);
        r.add("result", result == null ? JsonNull.INSTANCE : result);
        conn.send(r.toString());
    }

    private static void replyError(Connection conn, int id, String error) {
        JsonObject r = new JsonObject();
        r.addProperty("id", id);
        r.addProperty("error", error);
        conn.send(r.toString());
    }
}
