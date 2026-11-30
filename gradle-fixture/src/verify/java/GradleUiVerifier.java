import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipInputStream;

public class GradleUiVerifier {
    private static final String TEST_ID = "[engine:junit-jupiter]"
            + "/[class:gradlefixture.GradleFixtureTest]/[method:opensExampleDomain()]";

    public static void main(String[] args) throws Exception {
        Path project = Path.of("").toAbsolutePath().normalize();
        List<String> log = new CopyOnWriteArrayList<>();
        Process process = null;
        Protocol protocol = null;
        try {
            String wrapper = project.resolve(isWindows() ? "gradlew.bat" : "gradlew").toString();
            ProcessBuilder launcher = new ProcessBuilder(
                    wrapper, ":gradle-fixture:playwrightUi", "--console=plain")
                    .directory(project.toFile())
                    .redirectErrorStream(true);
            launcher.environment().put("PWUI_TRACE_MODE", "on");
            process = launcher.start();
            Process running = process;
            CompletableFuture<String> url = new CompletableFuture<>();
            Thread output = new Thread(() -> readOutput(running, log, url), "gradle-ui-verifier-output");
            output.setDaemon(true);
            output.start();
            String baseUrl = waitForUrl(process, url, log);

            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            protocol = new Protocol(http, discoverWebSocket(http, baseUrl));
            Map<String, Object> listed = protocol.call("listTests", null, 60);
            require(!listed.containsKey("error"), "listTests failed: " + listed);
            Object report = map(map(listed, "result")).get("report");
            require(containsMethod(report, "onProject"), "listTests has no onProject report");
            require(collectValues(report, "testId").contains(TEST_ID),
                    "Gradle test was not discovered: " + TEST_ID);

            Map<String, Object> run = protocol.call("runTests",
                    "{\"testIds\":[" + Json.quote(TEST_ID) + "]}", 120);
            require(!run.containsKey("error"), "runTests failed: " + run);
            require("passed".equals(map(run, "result").get("status")), "Test did not pass: " + run);

            Map<String, Object> attach = protocol.waitForAttachment(TEST_ID, 15);
            List<Object> attachments = list(map(attach, "params").get("attachments"));
            String tracePath = null;
            for (Object item : attachments) {
                Map<String, Object> attachment = map(item);
                if ("trace".equals(attachment.get("name"))) tracePath = (String) attachment.get("path");
            }
            require(tracePath != null, "onAttach has no trace: " + attach);
            byte[] zip = download(http, baseUrl, tracePath);
            require(hasTraceEntry(zip), "Trace archive has no trace.trace entry");
            System.out.println("GRADLE_FIXTURE_OK listTests=1 runTests=passed trace.trace=present");
        } catch (Exception error) {
            System.err.println("Gradle output tail:\n" + String.join("\n", tail(log)));
            throw error;
        } finally {
            if (protocol != null) protocol.close();
            killTree(process);
        }
    }

    private static void readOutput(Process process, List<String> log, CompletableFuture<String> url) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.add(line);
                String trimmed = line.trim();
                if (trimmed.startsWith("URL http://127.0.0.1:"))
                    url.complete(trimmed.substring(4).trim());
            }
        } catch (IOException error) {
            url.completeExceptionally(error);
        }
    }

    private static String waitForUrl(Process process, CompletableFuture<String> url, List<String> log)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            if (url.isDone()) return url.get(5, TimeUnit.SECONDS);
            if (!process.isAlive()) throw new IllegalStateException("Gradle exited before UI startup");
            Thread.sleep(100);
        }
        throw new IllegalStateException("UI URL was not printed in 120 seconds; log=" + tail(log));
    }

    private static String discoverWebSocket(HttpClient http, String baseUrl) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl))
                .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
        require(response.statusCode() == 302 || response.statusCode() == 301,
                "Expected UI redirect, got " + response.statusCode());
        String location = response.headers().firstValue("Location").orElse("");
        int start = location.indexOf("ws=");
        require(start >= 0, "UI redirect has no ws parameter: " + location);
        String value = location.substring(start + 3);
        int amp = value.indexOf('&');
        if (amp >= 0) value = value.substring(0, amp);
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static byte[] download(HttpClient http, String baseUrl, String tracePath) throws Exception {
        String uri = baseUrl + "trace/file?path=" + URLEncoder.encode(tracePath, StandardCharsets.UTF_8);
        HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(URI.create(uri))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        require(response.statusCode() == 200, "Trace download failed: HTTP " + response.statusCode());
        return response.body();
    }

    private static boolean hasTraceEntry(byte[] bytes) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            var entry = zip.getNextEntry();
            while (entry != null) {
                if ("trace.trace".equals(entry.getName())) return true;
                entry = zip.getNextEntry();
            }
        }
        return false;
    }

    private static boolean containsMethod(Object value, String method) {
        return findMethod(value, method) != null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findMethod(Object value, String method) {
        if (value instanceof Map<?, ?> raw) {
            Map<String, Object> map = (Map<String, Object>) raw;
            if (method.equals(map.get("method"))) return map;
            for (Object child : map.values()) {
                Map<String, Object> found = findMethod(child, method);
                if (found != null) return found;
            }
        } else if (value instanceof List<?> list) {
            for (Object child : list) {
                Map<String, Object> found = findMethod(child, method);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<Object> collectValues(Object value, String key) {
        List<Object> values = new ArrayList<>();
        collectValues(value, key, values);
        return values;
    }

    private static void collectValues(Object value, String key, List<Object> values) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey(key)) values.add(map.get(key));
            for (Object child : map.values()) collectValues(child, key, values);
        } else if (value instanceof List<?> list) {
            for (Object child : list) collectValues(child, key, values);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> value, String key) {
        return (Map<String, Object>) value.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return (List<Object>) value;
    }

    private static List<String> tail(List<String> log) {
        return log.subList(Math.max(0, log.size() - 40), log.size());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static boolean isWindows() {
        return java.io.File.separatorChar == '\\';
    }

    private static void killTree(Process process) {
        if (process == null) return;
        if (isWindows()) {
            try {
                new ProcessBuilder("taskkill", "/F", "/T", "/PID", Long.toString(process.pid()))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start().waitFor(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        process.destroy();
        try {
            if (process.isAlive() && !process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static final class Protocol implements AutoCloseable {
        private final WebSocket socket;
        private final AtomicInteger ids = new AtomicInteger();
        private final Map<Integer, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        private final BlockingQueue<Map<String, Object>> events = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();

        Protocol(HttpClient http, String uri) throws Exception {
            socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(URI.create(uri), new Listener()).get(10, TimeUnit.SECONDS);
        }

        Map<String, Object> call(String method, String params, long timeoutSeconds) throws Exception {
            int id = ids.incrementAndGet();
            CompletableFuture<Map<String, Object>> reply = new CompletableFuture<>();
            pending.put(id, reply);
            StringBuilder message = new StringBuilder("{\"id\":").append(id)
                    .append(",\"method\":").append(Json.quote(method));
            if (params != null) message.append(",\"params\":").append(params);
            message.append('}');
            socket.sendText(message.toString(), true).get(10, TimeUnit.SECONDS);
            try {
                return reply.get(timeoutSeconds, TimeUnit.SECONDS);
            } finally {
                pending.remove(id);
            }
        }

        Map<String, Object> waitForAttachment(String testId, long timeoutSeconds) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (System.nanoTime() < deadline) {
                Map<String, Object> event = events.poll(500, TimeUnit.MILLISECONDS);
                if (event == null) continue;
                Map<String, Object> attach = findMethod(event, "onAttach");
                if (attach != null && testId.equals(map(attach, "params").get("testId"))) return attach;
            }
            throw new IllegalStateException("No onAttach event for " + testId);
        }

        @Override
        public void close() {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                socket.abort();
            }
        }

        private final class Listener implements WebSocket.Listener {
            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                synchronized (partial) {
                    partial.append(data);
                    if (last) {
                        String text = partial.toString();
                        partial.setLength(0);
                        Map<String, Object> message = map(Json.parse(text));
                        Object id = message.get("id");
                        if (id instanceof Number && !message.containsKey("method")) {
                            CompletableFuture<Map<String, Object>> reply = pending.get(((Number) id).intValue());
                            if (reply != null) reply.complete(message);
                        } else {
                            events.add(message);
                        }
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                pending.values().forEach(reply -> reply.completeExceptionally(error));
            }
        }
    }

    private static final class Json {
        private final String text;
        private int offset;

        private Json(String text) {
            this.text = text;
        }

        static Object parse(String text) {
            Json json = new Json(text);
            Object value = json.value();
            json.space();
            if (json.offset != text.length()) throw json.error("Trailing content");
            return value;
        }

        static String quote(String value) {
            StringBuilder result = new StringBuilder("\"");
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '\"', '\\' -> result.append('\\').append(c);
                    case '\n' -> result.append("\\n");
                    case '\r' -> result.append("\\r");
                    case '\t' -> result.append("\\t");
                    default -> {
                        if (c < 0x20) result.append(String.format("\\u%04x", (int) c));
                        else result.append(c);
                    }
                }
            }
            return result.append('\"').toString();
        }

        private Object value() {
            space();
            if (offset >= text.length()) throw error("Expected value");
            return switch (text.charAt(offset)) {
                case '{' -> object();
                case '[' -> array();
                case '\"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            offset++;
            Map<String, Object> result = new LinkedHashMap<>();
            space();
            if (take('}')) return result;
            while (true) {
                space();
                String key = string();
                space();
                if (!take(':')) throw error("Expected ':'");
                result.put(key, value());
                space();
                if (take('}')) return result;
                if (!take(',')) throw error("Expected ','");
            }
        }

        private List<Object> array() {
            offset++;
            List<Object> result = new ArrayList<>();
            space();
            if (take(']')) return result;
            while (true) {
                result.add(value());
                space();
                if (take(']')) return result;
                if (!take(',')) throw error("Expected ','");
            }
        }

        private String string() {
            if (!take('\"')) throw error("Expected string");
            StringBuilder result = new StringBuilder();
            while (offset < text.length()) {
                char c = text.charAt(offset++);
                if (c == '\"') return result.toString();
                if (c != '\\') {
                    result.append(c);
                    continue;
                }
                char escaped = text.charAt(offset++);
                switch (escaped) {
                    case '\"', '\\', '/' -> result.append(escaped);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> {
                        result.append((char) Integer.parseInt(text.substring(offset, offset + 4), 16));
                        offset += 4;
                    }
                    default -> throw error("Unknown escape");
                }
            }
            throw error("Unclosed string");
        }

        private Object number() {
            int start = offset;
            while (offset < text.length() && "-+.eE0123456789".indexOf(text.charAt(offset)) >= 0) offset++;
            String value = text.substring(start, offset);
            if (value.isEmpty()) throw error("Expected number");
            return value.contains(".") || value.contains("e") || value.contains("E")
                    ? Double.valueOf(value) : Long.valueOf(value);
        }

        private Object literal(String expected, Object value) {
            if (!text.startsWith(expected, offset)) throw error("Expected " + expected);
            offset += expected.length();
            return value;
        }

        private boolean take(char expected) {
            if (offset < text.length() && text.charAt(offset) == expected) {
                offset++;
                return true;
            }
            return false;
        }

        private void space() {
            while (offset < text.length() && Character.isWhitespace(text.charAt(offset))) offset++;
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message + " at JSON offset " + offset);
        }
    }
}
