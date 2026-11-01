package e2e;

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
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Protocol-level E2E for playwright-ui-java (TASK9). Replaces
 * {@code spike.VerifyMvp}: same acceptance checks, but driven over HTTP/WS
 * instead of a browser — {@code mvn test} can run them. UI rendering is
 * covered by a manual browser smoke (see TASK9 «Проверка»).
 *
 * <p>Spawns {@code dev.playwrightui.Main} as a subprocess on a free port with
 * {@code --no-auto-compile} and {@code PWUI_TRACE_MODE=on}.
 *
 * <p>Expected demo tree (package {@code demo}, TASK4/6 state): 8 nodes —
 * 6 passed, 2 failed ({@code BrokenExpectationTest.wrongTitle} and the
 * aggregated {@code ParameterizedTest.sumTest}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class UiProtocolE2ETest {

    private static UiServerFixture ui;
    private static List<String> listTestIds;
    private static List<String> listTitles;
    private static List<JsonObject> runTele;
    private static String runStatus;

    @BeforeAll
    static void startServer() throws Exception {
        ui = UiServerFixture.start(true);
    }

    @AfterAll
    static void stopServer() {
        if (ui != null) ui.close();
    }

    @Test
    @Order(1)
    void mainPageServesUiModeHtml() throws Exception {
        HttpResponse<byte[]> redirect = ui.get("/");
        assertEquals(302, redirect.statusCode(), "GET / must redirect to uiMode.html");
        String location = redirect.headers().firstValue("Location").orElse("");
        assertTrue(location.contains("uiMode.html"), "redirect target is uiMode: " + location);
        assertTrue(location.contains("ws="), "redirect carries ws= endpoint: " + location);

        HttpResponse<String> page = ui.getFollowingRedirects("/");
        assertEquals(200, page.statusCode());
        String contentType = page.headers().firstValue("Content-Type").orElse("");
        assertTrue(contentType.contains("text/html"), "content-type: " + contentType);
        assertTrue(page.body().contains("uiMode"), "HTML must reference uiMode assets");
    }

    @Test
    @Order(2)
    void listTestsReturnsDemoTree() throws Exception {
        ensureListed();
        // TASK9 texts mention «3 tests (after TASK4 — 4)»; the demo project has
        // grown since then — assert the nodes VerifyMvp used to check.
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("example.com")
                        || t.contains("exampleDomain")),
                "ExampleDomainTest present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("getStarted")
                        || t.contains("Get started")),
                "PlaywrightDocsTest present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("wrongTitle")
                        || t.contains("падающий")),
                "BrokenExpectationTest present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("sumTest")),
                "parameterized sumTest present as one node: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("repeatOk")),
                "repeatOk present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("browserName")),
                "BrowserNameTest present: " + listTitles);
        // @TestFactory children are not expanded into the tree (TASK4)
        assertFalse(listTitles.stream().anyMatch(t -> t.contains("dynamicOk")
                        || t.contains("dyn-a")),
                "dynamic tests must stay hidden: " + listTitles);
        // parameterized method is exactly one node
        long sumNodes = listTitles.stream().filter(t -> t.contains("sumTest")).count();
        assertEquals(1, sumNodes, "sumTest is a single tree node: " + listTitles);
    }

    @Test
    @Order(3)
    void runAllProducesStatusAndCounts() throws Exception {
        ensureRan();
        assertEquals("failed", runStatus, "overall status — demo includes intentional failures");

        List<JsonObject> ends = UiServerFixture.eventsOfMethod(runTele, "onTestEnd");
        assertEquals(listTestIds.size(), ends.size(),
                "one onTestEnd per discovered test; ends=" + ends.size() + " ids=" + listTestIds);

        long passed = ends.stream()
                .filter(e -> "passed".equals(statusOf(e)))
                .count();
        long failed = ends.stream()
                .filter(e -> "failed".equals(statusOf(e)))
                .count();
        // current demo set: ExampleDomain, PlaywrightDocs, BrowserName,
        // Overloaded x2, repeatOk = 6 passed; wrongTitle + sumTest = 2 failed
        assertEquals(6, passed, "passed count; ends=" + summarize(ends));
        assertEquals(2, failed, "failed count; ends=" + summarize(ends));
        assertTrue(UiServerFixture.eventsOfMethod(runTele, "onTestBegin").size() >= ends.size(),
                "every finished test was begun");
    }

    @Test
    @Order(4)
    void failedTestHasTraceWithTraceEntry() throws Exception {
        ensureRan();
        List<JsonObject> attaches = UiServerFixture.eventsOfMethod(runTele, "onAttach");
        String tracePath = null;
        for (JsonObject attach : attaches) {
            JsonObject params = attach.getAsJsonObject("params");
            String testId = params.get("testId").getAsString();
            if (!testId.contains("BrokenExpectationTest")) continue;
            var attachments = params.getAsJsonArray("attachments");
            for (var a : attachments) {
                JsonObject att = a.getAsJsonObject();
                if ("trace".equals(att.get("name").getAsString())) {
                    tracePath = att.get("path").getAsString();
                }
            }
        }
        assertNotNull(tracePath, "onAttach trace for BrokenExpectationTest; attaches="
                + attaches.size());

        // TASK9 writes «/trace/<name> → 200»; the shipped route is
        // /trace/file?path=<abs zip> (spike/RESULT2.md). Both are covered:
        // missing name still 404s.
        String q = "/trace/file?path=" + java.net.URLEncoder.encode(tracePath, StandardCharsets.UTF_8);
        HttpResponse<byte[]> zip = ui.get(q);
        assertEquals(200, zip.statusCode(), "existing trace zip → 200: " + q);
        String zipType = zip.headers().firstValue("Content-Type").orElse("");
        assertEquals("application/zip", zipType, "trace content-type");
        assertTrue(UiServerFixture.zipHasTraceEntry(zip.body()),
                "trace zip contains trace.trace");

        HttpResponse<byte[]> missing = ui.get("/trace/no-such-trace-e2e.zip");
        assertEquals(404, missing.statusCode(), "missing trace name → 404");
    }

    @Test
    @Order(5)
    void failedTestExposesAssertionFailedError() throws Exception {
        ensureRan();
        List<JsonObject> ends = UiServerFixture.eventsOfMethod(runTele, "onTestEnd");
        JsonObject broken = ends.stream()
                .filter(e -> e.getAsJsonObject("params").get("testId").getAsString()
                        .contains("BrokenExpectationTest"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no onTestEnd for BrokenExpectationTest"));

        JsonObject params = broken.getAsJsonObject("params");
        assertTrue(params.has("testId"), "onTestEnd.testId");
        JsonObject result = params.getAsJsonObject("result");
        assertNotNull(result, "onTestEnd.result");
        assertEquals("failed", result.get("status").getAsString());
        assertTrue(result.has("duration"), "result.duration");
        assertTrue(result.has("errors"), "result.errors");
        assertFalse(result.getAsJsonArray("errors").isEmpty(), "failure must carry errors");

        String message = result.getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("message").getAsString();
        assertTrue(message.contains("AssertionFailedError"), "error type: " + message);
        assertTrue(message.contains("Totally Wrong Title"), "assertion message: " + message);
    }

    // ---------------- shared run state ----------------

    private static void ensureListed() throws Exception {
        if (listTestIds != null) return;
        ui.drainEvents();
        ui.call("initialize");
        JsonObject setup = ui.call("runGlobalSetup");
        assertTrue(setup.has("result"), "runGlobalSetup replies");
        ui.call("watch");
        ui.call("ping");

        JsonObject reply = ui.call("listTests", null, 60);
        assertFalse(reply.has("error"), "listTests protocol error: " + reply);
        assertTrue(reply.has("result"), "listTests reply: " + reply);
        JsonObject result = reply.getAsJsonObject("result");
        assertEquals("passed", result.get("status").getAsString());

        List<JsonObject> tele = new java.util.ArrayList<>();
        for (var el : result.getAsJsonArray("report")) {
            tele.add(el.getAsJsonObject());
        }
        assertFalse(UiServerFixture.eventsOfMethod(tele, "onProject").isEmpty(),
                "report contains onProject");
        JsonObject onProject = UiServerFixture.eventsOfMethod(tele, "onProject").get(0);
        listTitles = UiServerFixture.testTitles(onProject);
        listTestIds = UiServerFixture.testIds(onProject);
        assertFalse(listTestIds.isEmpty(), "discovery found demo tests");
    }

    private static void ensureRan() throws Exception {
        if (runTele != null) return;
        ensureListed();
        ui.drainEvents();
        JsonObject params = new JsonObject();
        com.google.gson.JsonArray ids = new com.google.gson.JsonArray();
        listTestIds.forEach(ids::add);
        params.add("testIds", ids);

        // Events stream on the WS listener while call() blocks for the final
        // {status} reply — drain them after the reply arrives.
        JsonObject reply = ui.call("runTests", params, 120);
        assertFalse(reply.has("error"), "runTests protocol error: " + reply);
        assertTrue(reply.has("result"), "runTests reply: " + reply);
        runStatus = reply.getAsJsonObject("result").get("status").getAsString();
        runTele = UiServerFixture.teleEvents(ui.drainEvents());
    }

    private static String statusOf(JsonObject onTestEnd) {
        return onTestEnd.getAsJsonObject("params").getAsJsonObject("result")
                .get("status").getAsString();
    }

    private static String summarize(List<JsonObject> ends) {
        StringBuilder sb = new StringBuilder();
        for (JsonObject e : ends) {
            JsonObject p = e.getAsJsonObject("params");
            sb.append(p.get("testId").getAsString()).append('=')
                    .append(statusOf(e)).append("; ");
        }
        return sb.toString();
    }
}
