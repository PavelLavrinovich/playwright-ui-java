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
import java.nio.file.Files;
import java.nio.file.Path;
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
 * <p>Before execution, template/factory methods are placeholders. After Run all,
 * their 12 concrete invocations/dynamic tests have independent results.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class UiProtocolE2ETest {

    private static UiServerFixture ui;
    private static List<String> listTestIds;
    private static List<String> listTitles;
    private static JsonObject listOnProject;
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
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("repeatMixed")),
                "repeatMixed placeholder present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("browserName")),
                "BrowserNameTest present: " + listTitles);
        assertTrue(listTitles.stream().anyMatch(t -> t.contains("dynamicOk")),
                "dynamicOk placeholder present: " + listTitles);
        assertFalse(listTitles.stream().anyMatch(t -> t.contains("dyn-a")),
                "dynamic children appear only during execution: " + listTitles);
        // parameterized method is exactly one node
        long sumNodes = listTitles.stream().filter(t -> t.contains("sumTest")).count();
        assertEquals(1, sumNodes, "sumTest is a single tree node: " + listTitles);

        assertEquals(List.of("@smoke"), tagsFor(listOnProject, "BrowserNameTest"));
        assertEquals(List.of("@smoke"), tagsFor(listOnProject, "ExampleDomainTest"));
        assertEquals(List.of("@parameterized", "@smoke"), tagsFor(listOnProject, "sumTest"));
        assertEquals(List.of(), tagsFor(listOnProject, "BrokenExpectationTest"));
    }

    @Test
    @Order(3)
    void runAllProducesStatusAndCounts() throws Exception {
        ensureRan();
        assertEquals("failed", runStatus, "overall status — demo includes intentional failures");

        List<JsonObject> ends = UiServerFixture.eventsOfMethod(runTele, "onTestEnd");
        assertEquals(18, ends.size(), "one onTestEnd per concrete test: " + summarize(ends));

        long passed = ends.stream()
                .filter(e -> "passed".equals(statusOf(e)))
                .count();
        long failed = ends.stream()
                .filter(e -> "failed".equals(statusOf(e)))
                .count();
        long skipped = ends.stream().filter(e -> "skipped".equals(statusOf(e))).count();
        assertEquals(12, passed, "passed count; ends=" + summarize(ends));
        assertEquals(5, failed, "failed count; ends=" + summarize(ends));
        assertEquals(1, skipped, "skipped count; ends=" + summarize(ends));
        assertEquals(ends.size(), UiServerFixture.eventsOfMethod(runTele, "onTestBegin").size(),
                "every finished test was begun exactly once");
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

    @Test
    @Order(6)
    void runtimeTestsHaveIndependentEventsErrorsAndTraces() throws Exception {
        ensureRan();
        List<JsonObject> begins = UiServerFixture.eventsOfMethod(runTele, "onTestBegin");
        List<JsonObject> ends = UiServerFixture.eventsOfMethod(runTele, "onTestEnd");
        List<JsonObject> attaches = UiServerFixture.eventsOfMethod(runTele, "onAttach");
        assertEquals(18, begins.size());
        assertEquals(18, ends.size());
        assertEquals(18, attaches.size());

        List<JsonObject> templates = ends.stream()
                .filter(e -> testId(e).contains("demo.ParameterizedTest")).toList();
        assertEquals(12, templates.size(), "3 parameterized + 2 repeated + 7 dynamic");
        assertEquals(3, templates.stream().filter(e -> testId(e).contains("sumTest")).count());
        assertEquals(2, templates.stream().filter(e -> testId(e).contains("repeatMixed")).count());
        assertEquals(7, templates.stream().filter(e -> testId(e).contains("[test-factory:")).count());
        assertEquals("passed", statusOf(endFor(ends, "sumTest(int, int)]/[test-template-invocation:#1]")));
        assertEquals("passed", statusOf(endFor(ends, "sumTest(int, int)]/[test-template-invocation:#2]")));
        assertEquals("failed", statusOf(endFor(ends, "sumTest(int, int)]/[test-template-invocation:#3]")));
        assertEquals("skipped", statusOf(endFor(ends, "[test-factory:dynamicOk()]/[dynamic-test:#3]")));

        java.util.Set<String> tracePaths = new java.util.HashSet<>();
        for (JsonObject end : ends) {
            String id = testId(end);
            assertEquals(1, begins.stream().filter(e -> testId(e).equals(id)).count(),
                    "one onTestBegin for " + id);
            JsonObject result = end.getAsJsonObject("params").getAsJsonObject("result");
            if ("failed".equals(statusOf(end)))
                assertFalse(result.getAsJsonArray("errors").isEmpty(), "failed node has its error: " + id);
            else if ("passed".equals(statusOf(end)))
                assertTrue(result.getAsJsonArray("errors").isEmpty(), "passed node has no sibling error: " + id);

            List<JsonObject> ownAttachments = attaches.stream()
                    .filter(e -> testId(e).equals(id)).toList();
            assertEquals(1, ownAttachments.size(), "one onAttach for " + id);
            String path = ownAttachments.get(0).getAsJsonObject("params")
                    .getAsJsonArray("attachments").get(0).getAsJsonObject().get("path").getAsString();
            tracePaths.add(path);
            String expectedName = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(id.getBytes(StandardCharsets.UTF_8)) + ".zip";
            assertEquals(expectedName, Path.of(path).getFileName().toString(),
                    "trace name is the full uniqueId: " + id);
            HttpResponse<byte[]> zip = ui.get("/trace/file?path="
                    + java.net.URLEncoder.encode(path, StandardCharsets.UTF_8));
            assertEquals(200, zip.statusCode(), "trace exists for " + id);
            assertTrue(UiServerFixture.zipHasTraceEntry(zip.body()), "trace.trace for " + id);
        }
        assertEquals(ends.size(), tracePaths.size(), "no trace is shared or overwritten");

        List<JsonObject> projects = UiServerFixture.eventsOfMethod(runTele, "onProject");
        JsonObject expanded = projects.get(projects.size() - 1);
        assertEquals(18, UiServerFixture.testIds(expanded).size());
        assertEquals(2, UiServerFixture.testTitles(expanded).stream()
                .filter("duplicate"::equals).count(), "equal display names remain separate");
        for (JsonObject test : UiServerFixture.testCases(expanded)) {
            if (!test.get("testId").getAsString().contains("demo.ParameterizedTest")) continue;
            JsonObject location = test.getAsJsonObject("location");
            assertTrue(location.get("file").getAsString().endsWith("ParameterizedTest.java"));
            assertTrue(location.get("line").getAsInt() > 0, "source line for " + test);
        }
        assertEquals(List.of("@parameterized", "@smoke"),
                tagsFor(expanded, "sumTest(int, int)]/[test-template-invocation:#1]"));
        assertEquals(List.of("@parameterized", "@repeated"),
                tagsFor(expanded, "repeatMixed(org.junit.jupiter.api.RepetitionInfo)]/[test-template-invocation:#2]"));
        assertNoDeferredPlaceholders(expanded);
    }

    @Test
    @Order(7)
    void selectedInvocationRerunsAloneAfterFreshDiscovery() throws Exception {
        ensureRan();
        JsonObject expanded = listProject();
        assertEquals(18, UiServerFixture.testIds(expanded).size(), "expanded tree survives discovery");
        assertNoDeferredPlaceholders(expanded);
        String selected = UiServerFixture.testIds(expanded).stream()
                .filter(id -> id.contains("sumTest(int, int)]/[test-template-invocation:#2]"))
                .findFirst().orElseThrow();
        String sibling = selected.replace("#2]", "#1]");
        Path siblingTrace = tracePath(sibling);
        assertTrue(Files.isRegularFile(siblingTrace), "sibling trace from Run all");
        Files.writeString(tracePath(selected), "stale trace");

        RunResult run = runSelected(selected);
        assertEquals("passed", run.status());
        assertEquals(1, run.ends().size(), summarize(run.ends()));
        assertEquals(selected, testId(run.ends().get(0)));
        assertTrue(Files.isRegularFile(siblingTrace), "selected run does not delete sibling trace");
        assertEquals(1, run.attaches().size());
        assertTrue(run.refreshRequested(), "stock UI is asked to reload the expanded tree");
        HttpResponse<byte[]> zip = ui.get("/trace/file?path=" + java.net.URLEncoder.encode(
                tracePath(selected).toString(), StandardCharsets.UTF_8));
        assertEquals(200, zip.statusCode());
        assertTrue(UiServerFixture.zipHasTraceEntry(zip.body()), "stale trace replaced by a real zip");
    }

    @Test
    @Order(8)
    void selectedNestedDynamicTestRerunsAlone() throws Exception {
        ensureRan();
        JsonObject expanded = listProject();
        String selected = UiServerFixture.testIds(expanded).stream()
                .filter(id -> id.contains("dynamicOk") && id.contains("[dynamic-container:#2]")
                                && id.endsWith("[dynamic-test:#1]"))
                .findFirst().orElseThrow(() -> new AssertionError("nested dynamic test not found"));

        RunResult run = runSelected(selected);
        assertEquals("failed", run.status());
        assertEquals(1, run.ends().size(), summarize(run.ends()));
        assertEquals(selected, testId(run.ends().get(0)));
        assertEquals("failed", statusOf(run.ends().get(0)));
        assertFalse(run.ends().get(0).getAsJsonObject("params").getAsJsonObject("result")
                .getAsJsonArray("errors").isEmpty());
        assertEquals(1, run.attaches().size());
    }

    @Test
    @Order(9)
    void freshDiscoveryPurgesStaleTemplateAndInvocationTraces() throws Exception {
        ensureRan();
        String template = "[engine:junit-jupiter]/[class:demo.ParameterizedTest]"
                + "/[test-template:sumTest(int, int)]";
        String staleInvocation = template + "/[test-template-invocation:#999]";
        Files.createDirectories(tracePath(template).getParent());
        Files.writeString(tracePath(template), "old aggregate");
        Files.writeString(tracePath(staleInvocation), "renamed invocation");

        JsonObject expanded = listProject();
        assertNoDeferredPlaceholders(expanded);
        assertFalse(Files.exists(tracePath(template)), "aggregate trace is obsolete");
        assertFalse(Files.exists(tracePath(staleInvocation)), "unknown invocation trace is purged");
        assertTrue(Files.isRegularFile(tracePath(template + "/[test-template-invocation:#1]")),
                "live invocation trace survives");
    }

    @Test
    @Order(10)
    void tagFilteredSubsetRunsOnlyMatchingTests() throws Exception {
        ensureRan();
        JsonObject expanded = listProject();
        List<String> selected = UiServerFixture.testCases(expanded).stream()
                .filter(test -> tagsOf(test).contains("@smoke"))
                .map(test -> test.get("testId").getAsString()).toList();
        assertEquals(5, selected.size(), "BrowserName + ExampleDomain + 3 sum invocations");

        RunResult run = runSelected(selected);
        assertEquals("failed", run.status(), "the tagged subset includes the failing sum invocation");
        assertEquals(5, run.ends().size(), summarize(run.ends()));
        assertEquals(new java.util.HashSet<>(selected),
                new java.util.HashSet<>(run.ends().stream().map(UiProtocolE2ETest::testId).toList()));
        assertTrue(run.ends().stream().noneMatch(end -> testId(end).contains("BrokenExpectationTest")));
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
        listOnProject = onProject;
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

    private static JsonObject listProject() throws Exception {
        ui.drainEvents();
        JsonObject reply = ui.call("listTests", null, 60);
        assertFalse(reply.has("error"), "listTests: " + reply);
        List<JsonObject> tele = new java.util.ArrayList<>();
        for (var event : reply.getAsJsonObject("result").getAsJsonArray("report"))
            tele.add(event.getAsJsonObject());
        return UiServerFixture.eventsOfMethod(tele, "onProject").get(0);
    }

    private static RunResult runSelected(String id) throws Exception {
        return runSelected(List.of(id));
    }

    private static RunResult runSelected(List<String> selected) throws Exception {
        ui.drainEvents();
        JsonObject params = new JsonObject();
        com.google.gson.JsonArray ids = new com.google.gson.JsonArray();
        selected.forEach(ids::add);
        params.add("testIds", ids);
        JsonObject reply = ui.call("runTests", params, 120);
        assertFalse(reply.has("error"), "runTests: " + reply);
        String status = reply.getAsJsonObject("result").get("status").getAsString();
        List<JsonObject> raw = ui.drainEvents();
        boolean refreshRequested = raw.stream().anyMatch(event ->
                "testFilesChanged".equals(event.get("method").getAsString())
                        && event.getAsJsonObject("params").getAsJsonArray("testFiles").isEmpty());
        List<JsonObject> tele = UiServerFixture.teleEvents(raw);
        return new RunResult(status, UiServerFixture.eventsOfMethod(tele, "onTestEnd"),
                UiServerFixture.eventsOfMethod(tele, "onAttach"), refreshRequested);
    }

    private record RunResult(String status, List<JsonObject> ends, List<JsonObject> attaches,
                             boolean refreshRequested) {}

    private static Path tracePath(String id) {
        String name = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(id.getBytes(StandardCharsets.UTF_8)) + ".zip";
        return ui.projectRoot.resolve(".playwright-ui/traces").resolve(name);
    }

    private static List<String> tagsFor(JsonObject project, String idFragment) {
        return UiServerFixture.testCases(project).stream()
                .filter(test -> test.get("testId").getAsString().contains(idFragment))
                .findFirst()
                .map(UiProtocolE2ETest::tagsOf)
                .orElseThrow(() -> new AssertionError("test not found: " + idFragment));
    }

    private static List<String> tagsOf(JsonObject test) {
        List<String> tags = new java.util.ArrayList<>();
        test.getAsJsonArray("tags").forEach(tag -> tags.add(tag.getAsString()));
        assertEquals(tags.stream().distinct().toList(), tags, "duplicate tags: " + tags);
        return tags;
    }

    private static JsonObject endFor(List<JsonObject> ends, String idFragment) {
        return ends.stream().filter(e -> testId(e).contains(idFragment)).findFirst()
                .orElseThrow(() -> new AssertionError("no onTestEnd containing " + idFragment));
    }

    private static String testId(JsonObject event) {
        return event.getAsJsonObject("params").get("testId").getAsString();
    }

    private static void assertNoDeferredPlaceholders(JsonObject project) {
        List<String> placeholders = UiServerFixture.testIds(project).stream()
                .filter(id -> !id.contains("/[test-template-invocation:") && !id.contains("/[dynamic-"))
                .filter(id -> id.contains("/[test-template:") || id.contains("/[test-factory:"))
                .toList();
        assertTrue(placeholders.isEmpty(), "expanded methods have no placeholder: " + placeholders);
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
