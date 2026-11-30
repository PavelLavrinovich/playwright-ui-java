package e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.playwrightui.TraceStore;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class CustomContextTracingE2ETest {

    private static final String USER_ACTIONS_ID = "[engine:junit-jupiter]"
            + "/[class:customfixture.CustomPlaywrightTest]/[method:userActions()]";
    private static final String FAILURE_ID = "[engine:junit-jupiter]"
            + "/[class:customfixture.CustomPlaywrightTest]/[method:intentionalFailure()]";
    private static final String BROWSER_NAME_ID = "[engine:junit-jupiter]"
            + "/[class:demo.BrowserNameTest]/[method:browserName()]";
    private static final String BROKEN_ID = "[engine:junit-jupiter]"
            + "/[class:demo.BrokenExpectationTest]/[method:wrongTitle()]";

    @Test
    @Order(1)
    void plainJUnitRunIsInert() throws Exception {
        Path trace = TraceStore.tracePath(USER_ACTIONS_ID);
        Files.deleteIfExists(trace);
        Launcher launcher = LauncherFactory.create();
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectMethod("customfixture.CustomPlaywrightTest", "userActions"))
                .build();
        launcher.execute(request, listener);

        assertEquals(1, listener.getSummary().getTestsSucceededCount());
        assertEquals(0, listener.getSummary().getTestsFailedCount());
        assertFalse(Files.exists(trace), "plain mvn test must not create a PWUI trace");
    }

    @Test
    @Order(2)
    void onRecordsRealUserActionsAndDiagnosesConflicts() throws Exception {
        RunResult run = runAll("on");
        assertEquals("failed", run.status());
        assertEquals(5, run.ends().size(), summarize(run.ends()));
        assertEquals("passed", statusOf(run.ends(), "userActions"));
        assertEquals("passed", statusOf(run.ends(), "duplicateRegistration"));
        assertEquals("passed", statusOf(run.ends(), "alreadyStartedTracing"));
        assertEquals("failed", statusOf(run.ends(), "intentionalFailure"));
        assertEquals(4, run.attaches().size(), "the foreign tracing session has no PWUI attachment");

        byte[] zip = traceBytes(run, "userActions");
        String actions = new String(requiredEntry(zip, "trace.trace"), StandardCharsets.UTF_8);
        assertTrue(actions.contains("\"method\":\"click\""), actions);
        assertTrue(actions.contains("frame-snapshot"), "DOM snapshots are recorded");
        String network = new String(requiredEntry(zip, "trace.network"), StandardCharsets.UTF_8);
        assertTrue(network.contains("/api"), network);

        assertNotNull(traceBytes(run, "duplicateRegistration"));
        assertNotNull(traceBytes(run, "intentionalFailure"));
        assertNoTrace(run, "alreadyStartedTracing");
    }

    @Test
    @Order(3)
    void retainOnFailureKeepsFailuresAndPassedRerunLeavesNoTrace() throws Exception {
        try (UiServerFixture ui = UiServerFixture.start(true, "customfixture", "retain-on-failure")) {
            RunResult first = runAll(ui);
            assertEquals(5, first.ends().size(), summarize(first.ends()));
            assertEquals(1, first.attaches().size());
            assertNotNull(traceBytes(first, "intentionalFailure"));
            assertNoTrace(first, "userActions");
            assertNoTrace(first, "duplicateRegistration");
            assertNoTrace(first, "alreadyStartedTracing");

            RunResult passedRerun = runSelected(ui, testId(first.ends(), "userActions"));
            assertEquals("passed", passedRerun.status());
            assertEquals(1, passedRerun.ends().size());
            assertNoTrace(passedRerun, "userActions");

            RunResult failedRerun = runSelected(ui, testId(first.ends(), "intentionalFailure"));
            assertEquals("failed", failedRerun.status());
            assertEquals(1, failedRerun.ends().size());
            assertNotNull(traceBytes(failedRerun, "intentionalFailure"));
        }
    }

    @Test
    @Order(4)
    void offNeverStartsOrSavesPwuiTracing() throws Exception {
        RunResult run = runAll("off");
        assertEquals(5, run.ends().size(), summarize(run.ends()));
        assertEquals(4, run.ends().stream().filter(end -> "passed".equals(statusOf(end))).count());
        assertEquals(1, run.ends().stream().filter(end -> "failed".equals(statusOf(end))).count());
        assertEquals(1, run.attaches().size(), "trace=off still allows an independent failure screenshot");
        JsonObject screenshot = attachment(run, "intentionalFailure", "screenshot");
        assertEquals("image/png", screenshot.get("contentType").getAsString());
        for (JsonObject end : run.ends()) {
            assertFalse(Files.exists(TraceStore.tracePath(testId(end))), testId(end));
        }
    }

    @Test
    @Order(5)
    void historyKeepsIndependentArtifactsAcrossRuns() throws Exception {
        try (UiServerFixture ui = UiServerFixture.start(true, "customfixture", "on")) {
            Path history = ui.projectRoot.resolve(".playwright-ui/history");
            Set<String> before = runIds(history);

            RunResult first = runSelected(ui, USER_ACTIONS_ID);
            assertEquals("passed", first.status());
            Set<String> afterFirst = runIds(history);
            Path firstRun = newRun(history, before, afterFirst);
            Path firstArtifact = historyArtifact(firstRun);
            byte[] firstBytes = Files.readAllBytes(firstArtifact);
            assertTrue(UiServerFixture.zipHasTraceEntry(firstBytes));

            RunResult second = runSelected(ui, USER_ACTIONS_ID);
            assertEquals("passed", second.status());
            Path secondRun = newRun(history, afterFirst, runIds(history));
            Path secondArtifact = historyArtifact(secondRun);
            assertFalse(firstRun.equals(secondRun));
            assertFalse(firstArtifact.equals(secondArtifact));
            assertTrue(Files.exists(firstArtifact), "rerun does not delete the previous snapshot");
            assertTrue(Files.exists(secondArtifact));
            assertTrue(UiServerFixture.zipHasTraceEntry(Files.readAllBytes(secondArtifact)));
            assertArrayEquals(firstBytes, Files.readAllBytes(firstArtifact),
                    "the first history artifact is unchanged");

            String query = "/trace/file?path=" + java.net.URLEncoder.encode(
                    firstArtifact.toAbsolutePath().toString(), StandardCharsets.UTF_8);
            assertEquals(200, ui.get(query).statusCode());
            assertTrue(UiServerFixture.zipHasTraceEntry(ui.get(query).body()));
        }
    }

    @Test
    @Order(6)
    void libraryVideoAndFailureScreenshotAreAttached() throws Exception {
        try (UiServerFixture ui = UiServerFixture.start(true, "demo", "on",
                Map.of("PWUI_VIDEO_MODE", "retain-on-failure"))) {
            RunResult run = runSelected(ui, BROWSER_NAME_ID, BROKEN_ID);
            assertEquals("failed", run.status());
            assertEquals(2, run.ends().size(), summarize(run.ends()));

            assertNotNull(attachment(run, "BrowserNameTest", "trace"));
            assertNoAttachment(run, "BrowserNameTest", "video");
            assertNoAttachment(run, "BrowserNameTest", "screenshot");
            assertNotNull(attachment(run, "BrokenExpectationTest", "trace"));
            byte[] video = artifactBytes(attachment(run, "BrokenExpectationTest", "video"));
            byte[] screenshot = artifactBytes(attachment(run, "BrokenExpectationTest", "screenshot"));
            assertWebm(video);
            assertPng(screenshot);
            assertFalse(Files.exists(TraceStore.videoPath(BROWSER_NAME_ID)));
            assertFalse(Files.exists(TraceStore.screenshotPath(BROWSER_NAME_ID)));
        }
    }

    @Test
    @Order(7)
    void userVideoIsAttachedAndFixtureOriginalIsPreserved() throws Exception {
        try (UiServerFixture ui = UiServerFixture.start(true, "customfixture", "on",
                Map.of("PWUI_VIDEO_MODE", "on"))) {
            List<Path> before = userVideos(ui.projectRoot);
            RunResult run = runSelected(ui, USER_ACTIONS_ID, FAILURE_ID);
            assertEquals("failed", run.status());

            assertNotNull(attachment(run, "userActions", "trace"));
            assertWebm(artifactBytes(attachment(run, "userActions", "video")));
            assertNoAttachment(run, "userActions", "screenshot");
            assertWebm(artifactBytes(attachment(run, "intentionalFailure", "video")));
            assertPng(artifactBytes(attachment(run, "intentionalFailure", "screenshot")));

            List<Path> originals = userVideos(ui.projectRoot);
            List<Path> added = new java.util.ArrayList<>(originals);
            added.removeAll(before);
            assertEquals(2, added.size(), "each test finalized its fixture recording");
            assertTrue(originals.containsAll(before), "previous fixture recordings are preserved");
            for (Path original : originals) assertWebm(Files.readAllBytes(original));
        }
    }

    private static List<Path> userVideos(Path projectRoot) throws Exception {
        Path directory = projectRoot.resolve("target/custom-videos");
        if (!Files.isDirectory(directory)) return List.of();
        try (var paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".webm")).toList();
        }
    }

    private static JsonObject attachment(RunResult run, String idFragment, String name) {
        JsonObject attach = run.attaches().stream()
                .filter(event -> testId(event).contains(idFragment)).findFirst()
                .orElseThrow(() -> new AssertionError("no attachments for " + idFragment));
        for (var element : attach.getAsJsonObject("params").getAsJsonArray("attachments")) {
            JsonObject attachment = element.getAsJsonObject();
            if (name.equals(attachment.get("name").getAsString())) return attachment;
        }
        throw new AssertionError("no " + name + " attachment for " + idFragment + ": " + attach);
    }

    private static void assertNoAttachment(RunResult run, String idFragment, String name) {
        for (JsonObject event : run.attaches()) {
            if (!testId(event).contains(idFragment)) continue;
            for (var element : event.getAsJsonObject("params").getAsJsonArray("attachments")) {
                JsonObject attachment = element.getAsJsonObject();
                assertFalse(name.equals(attachment.get("name").getAsString()),
                        "unexpected " + name + " for " + idFragment);
            }
        }
    }

    private static byte[] artifactBytes(JsonObject attachment) throws Exception {
        return Files.readAllBytes(Path.of(attachment.get("path").getAsString()));
    }

    private static void assertWebm(byte[] bytes) {
        assertTrue(bytes.length > 100, "video is finalized and non-empty");
        assertEquals(0x1a, bytes[0] & 0xff);
        assertEquals(0x45, bytes[1] & 0xff);
        assertEquals(0xdf, bytes[2] & 0xff);
        assertEquals(0xa3, bytes[3] & 0xff);
    }

    private static void assertPng(byte[] bytes) {
        assertTrue(bytes.length > 100, "screenshot is non-empty");
        assertEquals((byte) 0x89, bytes[0]);
        assertEquals((byte) 0x50, bytes[1]);
        assertEquals((byte) 0x4e, bytes[2]);
        assertEquals((byte) 0x47, bytes[3]);
    }

    private static Set<String> runIds(Path history) throws Exception {
        if (!Files.isDirectory(history)) return Set.of();
        try (var paths = Files.list(history)) {
            return paths.filter(Files::isDirectory)
                    .filter(path -> Files.isRegularFile(path.resolve("run.json")))
                    .map(path -> path.getFileName().toString())
                    .collect(java.util.stream.Collectors.toSet());
        }
    }

    private static Path newRun(Path history, Set<String> before, Set<String> after) {
        Set<String> added = new HashSet<>(after);
        added.removeAll(before);
        assertEquals(1, added.size(), added.toString());
        return history.resolve(added.iterator().next());
    }

    private static Path historyArtifact(Path runDir) throws Exception {
        JsonObject run = JsonParser.parseString(Files.readString(runDir.resolve("run.json")))
                .getAsJsonObject();
        assertEquals("playwright-ui-java/run-v1", run.get("schema").getAsString());
        JsonObject test = run.getAsJsonArray("tests").get(0).getAsJsonObject();
        assertEquals(USER_ACTIONS_ID, test.get("testId").getAsString());
        JsonObject attachment = test.getAsJsonArray("attachments").get(0).getAsJsonObject();
        assertEquals("trace", attachment.get("name").getAsString());
        Path artifact = runDir.resolve(attachment.get("path").getAsString()).normalize();
        assertTrue(artifact.startsWith(runDir));
        return artifact;
    }

    private static RunResult runAll(String mode) throws Exception {
        try (UiServerFixture ui = UiServerFixture.start(true, "customfixture", mode)) {
            return runAll(ui);
        }
    }

    private static RunResult runAll(UiServerFixture ui) throws Exception {
        ui.drainEvents();
        ui.call("initialize");
        ui.call("runGlobalSetup");
        JsonObject listed = ui.call("listTests", null, 60);
        assertTrue(listed.has("result"), listed.toString());
        List<JsonObject> report = new java.util.ArrayList<>();
        for (var element : listed.getAsJsonObject("result").getAsJsonArray("report")) {
            report.add(element.getAsJsonObject());
        }
        List<String> ids = UiServerFixture.testIds(
                UiServerFixture.eventsOfMethod(report, "onProject").get(0));
        assertEquals(5, ids.size(), ids.toString());
        return runSelected(ui, ids.toArray(String[]::new));
    }

    private static RunResult runSelected(UiServerFixture ui, String... ids) throws Exception {
        ui.drainEvents();
        JsonObject params = new JsonObject();
        JsonArray testIds = new JsonArray();
        for (String id : ids) testIds.add(id);
        params.add("testIds", testIds);
        JsonObject reply = ui.call("runTests", params, 120);
        assertTrue(reply.has("result"), reply.toString());
        String status = reply.getAsJsonObject("result").get("status").getAsString();
        List<JsonObject> tele = UiServerFixture.teleEvents(ui.drainEvents());
        return new RunResult(status, UiServerFixture.eventsOfMethod(tele, "onTestEnd"),
                UiServerFixture.eventsOfMethod(tele, "onAttach"));
    }

    private static byte[] traceBytes(RunResult run, String idFragment) throws Exception {
        JsonObject attach = run.attaches().stream()
                .filter(event -> testId(event).contains(idFragment)).findFirst()
                .orElseThrow(() -> new AssertionError("no trace attachment for " + idFragment));
        String path = attach.getAsJsonObject("params").getAsJsonArray("attachments")
                .get(0).getAsJsonObject().get("path").getAsString();
        return Files.readAllBytes(Path.of(path));
    }

    private static byte[] requiredEntry(byte[] zip, String name) throws Exception {
        byte[] entry = UiServerFixture.zipEntry(zip, name);
        assertNotNull(entry, "zip entry " + name);
        return entry;
    }

    private static void assertNoTrace(RunResult run, String idFragment) {
        String id = testId(run.ends(), idFragment);
        assertTrue(run.attaches().stream().noneMatch(attach -> testId(attach).equals(id)));
        assertFalse(Files.exists(TraceStore.tracePath(id)), id);
    }

    private static String statusOf(List<JsonObject> ends, String idFragment) {
        JsonObject end = endFor(ends, idFragment);
        return end.getAsJsonObject("params").getAsJsonObject("result").get("status").getAsString();
    }

    private static String statusOf(JsonObject end) {
        return end.getAsJsonObject("params").getAsJsonObject("result").get("status").getAsString();
    }

    private static String testId(List<JsonObject> ends, String idFragment) {
        return testId(endFor(ends, idFragment));
    }

    private static JsonObject endFor(List<JsonObject> ends, String idFragment) {
        return ends.stream().filter(end -> testId(end).contains(idFragment)).findFirst()
                .orElseThrow(() -> new AssertionError("no onTestEnd for " + idFragment));
    }

    private static String testId(JsonObject event) {
        return event.getAsJsonObject("params").get("testId").getAsString();
    }

    private static String summarize(List<JsonObject> ends) {
        return ends.stream().map(end -> testId(end) + "=" + statusOf(end)).toList().toString();
    }

    private record RunResult(String status, List<JsonObject> ends, List<JsonObject> attaches) {}
}
