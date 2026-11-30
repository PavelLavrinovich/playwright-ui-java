package e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Protocol contract between the Java backend and the stock Playwright uiMode
 * frontend (TASK9). Catches regressions when a Playwright upgrade reshapes
 * static assets or the test-server protocol.
 *
 * <p>HTTP routes and WS methods required by the frontend; JSON shape of
 * {@code onTestEnd}. {@code /trace/file/<entry>?trace=...} (TASK1) is live and
 * checked here — it is no longer {@code @Disabled}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class UiProtocolContractTest {

    private static UiServerFixture ui;

    @BeforeAll
    static void startServer() throws Exception {
        ui = UiServerFixture.start(true);
    }

    @AfterAll
    static void stopServer() {
        if (ui != null) ui.close();
    }

    // ---------------- HTTP ----------------

    @Test
    @Order(1)
    void httpRootRedirectsToUiMode() throws Exception {
        HttpResponse<byte[]> root = ui.get("/");
        assertEquals(302, root.statusCode(), "GET /");
        String location = root.headers().firstValue("Location").orElse("");
        assertTrue(location.startsWith("/trace/uiMode.html?"), "Location: " + location);
        assertTrue(location.contains("ws="), "Location carries ws=: " + location);
        assertTrue(location.contains("pathSeparator="), "Location carries pathSeparator=: " + location);
    }

    @Test
    @Order(2)
    void httpUiModeHtmlIs200Html() throws Exception {
        HttpResponse<String> page = ui.getFollowingRedirects("/trace/uiMode.html");
        assertEquals(200, page.statusCode());
        assertTrue(page.headers().firstValue("Content-Type").orElse("").contains("text/html"));
        assertTrue(page.body().contains("uiMode"), "marker in HTML");
    }

    @Test
    @Order(3)
    void httpTraceMissingNameIs404() throws Exception {
        HttpResponse<byte[]> missing = ui.get("/trace/definitely-missing-contract.zip");
        assertEquals(404, missing.statusCode());
    }

    @Test
    @Order(4)
    void httpTraceFileMissingIs404() throws Exception {
        Path absent = ui.projectRoot.resolve(".playwright-ui/traces/missing-contract.zip");
        HttpResponse<byte[]> r = ui.get("/trace/file?path="
                + java.net.URLEncoder.encode(absent.toString(), StandardCharsets.UTF_8));
        assertEquals(404, r.statusCode());
    }

    @Test
    @Order(5)
    void httpTraceZipAndZipEntryRoutes() throws Exception {
        // Produce one failing-test trace via a short run, then hit TASK1 routes.
        List<String> ids = listTestIds();
        String brokenId = ids.stream()
                .filter(id -> id.contains("BrokenExpectationTest"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("BrokenExpectationTest not discovered"));

        ui.drainEvents();
        JsonObject params = new JsonObject();
        JsonArray arr = new JsonArray();
        arr.add(brokenId);
        params.add("testIds", arr);
        JsonObject reply = ui.call("runTests", params, 120);
        assertFalse(reply.has("error"), "runTests: " + reply);
        List<JsonObject> tele = UiServerFixture.teleEvents(ui.drainEvents());

        String tracePath = null;
        for (JsonObject attach : UiServerFixture.eventsOfMethod(tele, "onAttach")) {
            JsonObject a = attach.getAsJsonObject("params").getAsJsonArray("attachments")
                    .get(0).getAsJsonObject();
            if ("trace".equals(a.get("name").getAsString())) {
                tracePath = a.get("path").getAsString();
            }
        }
        assertNotNull(tracePath, "onAttach delivered a trace path");

        // Existing zip: /trace/file?path= → 200 application/zip
        HttpResponse<byte[]> zip = ui.get("/trace/file?path="
                + java.net.URLEncoder.encode(tracePath, StandardCharsets.UTF_8));
        assertEquals(200, zip.statusCode(), "existing zip");
        assertEquals("application/zip", zip.headers().firstValue("Content-Type").orElse(""));
        assertTrue(UiServerFixture.zipHasTraceEntry(zip.body()), "zip has trace.trace");

        // TASK1: /trace/file/<entry>?trace=file?path=<zip>
        // entry "trace.trace" is inside every Playwright zip
        String traceParam = "file?path=" + java.net.URLEncoder.encode(tracePath, StandardCharsets.UTF_8);
        String entryUrl = "/trace/file/trace.trace?trace="
                + java.net.URLEncoder.encode(traceParam, StandardCharsets.UTF_8);
        HttpResponse<byte[]> entry = ui.get(entryUrl);
        assertEquals(200, entry.statusCode(), "zip entry via TASK1 route: " + entryUrl);

        // Missing entry inside a real zip → 404 (or project-source fallback, still 404 here)
        String missingEntry = "/trace/file/no-such-entry.bin?trace="
                + java.net.URLEncoder.encode(traceParam, StandardCharsets.UTF_8);
        HttpResponse<byte[]> miss = ui.get(missingEntry);
        assertEquals(404, miss.statusCode(), "missing zip entry");
    }

    // ---------------- WS methods ----------------

    @Test
    @Order(6)
    void wsRequestMethodsDoNotError() throws Exception {
        for (String method : List.of("initialize", "ping", "watch", "resizeTerminal",
                "runGlobalTeardown", "checkBrowsers", "runGlobalSetup")) {
            JsonObject reply = ui.call(method, null, 15);
            assertFalse(reply.has("error"),
                    "method " + method + " must not be a protocol error: " + reply);
            assertTrue(reply.has("result") || reply.has("id"),
                    "method " + method + " must reply: " + reply);
        }
    }

    @Test
    @Order(7)
    void wsOpenDoesNotErrorWithoutOpenCmd() throws Exception {
        // no --open-cmd configured: server logs and replies null, no protocol error
        JsonObject params = new JsonObject();
        JsonObject location = new JsonObject();
        location.addProperty("file", ui.projectRoot.resolve("src/test/java/demo/BrowserNameTest.java")
                .toString());
        location.addProperty("line", 1);
        location.addProperty("column", 1);
        params.add("location", location);
        JsonObject reply = ui.call("open", params, 15);
        assertFalse(reply.has("error"), "open: " + reply);
    }

    @Test
    @Order(8)
    void wsStopTestsDoesNotErrorWhenIdle() throws Exception {
        JsonObject reply = ui.call("stopTests", null, 15);
        assertFalse(reply.has("error"), "stopTests: " + reply);
    }

    @Test
    @Order(9)
    void wsListTestsAndRunEmitLifecycleEvents() throws Exception {
        List<String> ids = listTestIds();
        // BrowserNameTest is local and fast — enough to observe the event contract
        String fastId = ids.stream()
                .filter(id -> id.contains("BrowserNameTest"))
                .findFirst()
                .orElse(ids.get(0));

        ui.drainEvents();
        JsonObject params = new JsonObject();
        JsonArray arr = new JsonArray();
        arr.add(fastId);
        params.add("testIds", arr);
        JsonObject reply = ui.call("runTests", params, 120);
        assertFalse(reply.has("error"), "runTests: " + reply);
        List<JsonObject> tele = UiServerFixture.teleEvents(ui.drainEvents());

        List<JsonObject> begins = UiServerFixture.eventsOfMethod(tele, "onTestBegin");
        List<JsonObject> ends = UiServerFixture.eventsOfMethod(tele, "onTestEnd");
        assertFalse(begins.isEmpty(), "onTestBegin observed");
        assertFalse(ends.isEmpty(), "onTestEnd observed");
        assertOnTestEndShape(ends.get(0));
    }

    @Test
    @Order(10)
    void onTestEndCarriesRequiredFields() throws Exception {
        // Dedicated run of the intentional failure so errors[] is non-empty
        List<String> ids = listTestIds();
        String brokenId = ids.stream()
                .filter(id -> id.contains("BrokenExpectationTest"))
                .findFirst()
                .orElseThrow();

        ui.drainEvents();
        JsonObject params = new JsonObject();
        JsonArray arr = new JsonArray();
        arr.add(brokenId);
        params.add("testIds", arr);
        JsonObject reply = ui.call("runTests", params, 120);
        assertFalse(reply.has("error"));
        List<JsonObject> ends = UiServerFixture.eventsOfMethod(
                UiServerFixture.teleEvents(ui.drainEvents()), "onTestEnd");
        assertFalse(ends.isEmpty());
        JsonObject end = ends.get(0);
        assertOnTestEndShape(end);

        JsonObject result = end.getAsJsonObject("params").getAsJsonObject("result");
        assertEquals("failed", result.get("status").getAsString());
        JsonArray errors = result.getAsJsonArray("errors");
        assertTrue(errors.size() >= 1, "failed test must report errors");
        JsonObject err = errors.get(0).getAsJsonObject();
        assertTrue(err.has("message"), "error.message");
        assertTrue(err.get("message").getAsString().contains("AssertionFailedError"),
                "message names the assertion: " + err.get("message"));
    }

    @Test
    @Order(11)
    void testFilesChangedEventFiresOnSourceTouch() throws Exception {
        Path probe = ui.projectRoot.resolve("src/test/java/demo/__ContractWatchProbe.java");
        Files.deleteIfExists(probe);
        ui.drainEvents();
        try {
            Files.writeString(probe, """
                    package demo;
                    // temporary probe for testFilesChanged (TASK9 contract)
                    class __ContractWatchProbe {}
                    """, StandardCharsets.UTF_8);
            List<JsonObject> events = ui.collectReportEvents("testFilesChanged", 15);
            assertTrue(events.stream().anyMatch(e ->
                            e.has("method") && "testFilesChanged".equals(e.get("method").getAsString())),
                    "watch must broadcast testFilesChanged; saw=" + eventNames(events));
        } finally {
            Files.deleteIfExists(probe);
            // let the watcher settle; a second delete also emits, that is fine
            ui.collectReportEvents("testFilesChanged", 3);
        }
    }

    @Test
    @Order(12)
    void onErrorEmittedOnCompileFailure() throws Exception {
        // onError is a teleReporter event the frontend renders as a broken file.
        // It only fires when auto-compile is on (TASK5) and mvn test-compile
        // fails — a dedicated server so the shared one keeps --no-auto-compile.
        //
        // A failed incremental test-compile WIPES target/test-classes, so this
        // test must restore the demo fixtures afterwards or every later
        // discovery-based test sees an empty tree.
        Path probe = ui.projectRoot.resolve("src/test/java/demo/__BrokenCompileProbe.java");
        Files.deleteIfExists(probe);
        try (UiServerFixture compiling = UiServerFixture.start(false)) {
            Files.writeString(probe, """
                    package demo;
                    class __BrokenCompileProbe {
                        void oops( { // deliberate syntax error
                    }
                    """, StandardCharsets.UTF_8);
            compiling.call("initialize");
            JsonObject reply = compiling.call("listTests", null, 120);
            assertFalse(reply.has("error"), "listTests must reply even on compile failure: " + reply);
            JsonObject result = reply.getAsJsonObject("result");
            assertEquals("failed", result.get("status").getAsString(),
                    "compile failure → listTests status failed");
            List<JsonObject> tele = new java.util.ArrayList<>();
            for (var el : result.getAsJsonArray("report")) {
                tele.add(el.getAsJsonObject());
            }
            List<JsonObject> errors = UiServerFixture.eventsOfMethod(tele, "onError");
            assertFalse(errors.isEmpty(), "report must contain onError; tele=" + eventNames(tele));
            JsonObject err = errors.get(0).getAsJsonObject("params").getAsJsonObject("error");
            assertTrue(err.has("message"), "onError.error.message");
        } finally {
            Files.deleteIfExists(probe);
            restoreTestClasses();
        }
    }

    /** Recompiles demo test classes after a deliberate compile failure wiped them. */
    private static void restoreTestClasses() throws Exception {
        String mvn = java.io.File.separatorChar == '\\' ? "mvn.cmd" : "mvn";
        ProcessBuilder pb = new ProcessBuilder(mvn, "-o", "-q", "-pl", "demo", "-am", "test-compile");
        pb.directory(ui.projectRoot.getParent().toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            p.destroyForcibly();
            throw new IllegalStateException("mvn test-compile restore failed");
        }
    }

    // ---------------- helpers ----------------

    private static void assertOnTestEndShape(JsonObject onTestEnd) {
        assertEquals("onTestEnd", onTestEnd.get("method").getAsString());
        JsonObject params = onTestEnd.getAsJsonObject("params");
        assertTrue(params.has("testId"), "onTestEnd.params.testId");
        assertFalse(params.get("testId").getAsString().isBlank(), "testId non-blank");
        assertTrue(params.has("result"), "onTestEnd.params.result");
        JsonObject result = params.getAsJsonObject("result");
        assertTrue(result.has("status"), "result.status");
        assertTrue(result.has("duration"), "result.duration");
        assertTrue(result.has("errors"), "result.errors");
        assertTrue(result.get("errors").isJsonArray(), "result.errors is array");
    }

    private static List<String> listTestIds() throws Exception {
        ui.drainEvents();
        ui.call("initialize");
        ui.call("runGlobalSetup");
        JsonObject reply = ui.call("listTests", null, 60);
        assertFalse(reply.has("error"), "listTests: " + reply);
        JsonObject result = reply.getAsJsonObject("result");
        List<JsonObject> tele = new java.util.ArrayList<>();
        for (var el : result.getAsJsonArray("report")) {
            tele.add(el.getAsJsonObject());
        }
        List<JsonObject> projects = UiServerFixture.eventsOfMethod(tele, "onProject");
        assertTrue(!projects.isEmpty(), "onProject in report: " + reply);
        List<String> ids = UiServerFixture.testIds(projects.get(0));
        assertTrue(!ids.isEmpty(),
                "discovery found demo tests (are target/test-classes populated?): " + ids);
        return ids;
    }

    private static String eventNames(List<JsonObject> events) {
        StringBuilder sb = new StringBuilder();
        for (JsonObject e : events) {
            if (e.has("method")) sb.append(e.get("method").getAsString()).append(' ');
            else sb.append("? ");
        }
        return sb.toString();
    }
}
