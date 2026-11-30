package e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(value = 120, unit = TimeUnit.SECONDS)
class SourceRootsE2ETest {
    private static final String ID = "[engine:junit-jupiter]"
            + "/[class:extrafixture.AdditionalRootTest]/[method:runsFromAdditionalRoot()]";

    @Test
    void additionalRootSupportsDiscoveryWatchSourceOpenAndRun() throws Exception {
        Path project = Path.of("").toAbsolutePath();
        Path source = project.resolve("src/test/extra java/extrafixture/AdditionalRootTest.java");
        Path opened = project.resolve("target/opened-source.txt");
        Files.deleteIfExists(opened);
        String openCommand = java.io.File.separatorChar == '\\'
                ? "cmd /c echo {file} > target/opened-source.txt"
                : "sh -c \"echo {file} > target/opened-source.txt\"";
        List<String> args = List.of(
                "--test-source-root", "src/test/extra java",
                "--main-source-root", "src/main/java",
                "--open-cmd", openCommand);
        try (UiServerFixture ui = UiServerFixture.start(true, "extrafixture", "on", Map.of(), args)) {
            JsonObject listed = ui.call("listTests", null, 60);
            List<JsonObject> report = new java.util.ArrayList<>();
            for (var element : listed.getAsJsonObject("result").getAsJsonArray("report"))
                report.add(element.getAsJsonObject());
            JsonObject test = UiServerFixture.testCases(
                    UiServerFixture.eventsOfMethod(report, "onProject").get(0)).get(0);
            assertEquals(ID, test.get("testId").getAsString());
            assertEquals(project.relativize(source).toString(),
                    test.getAsJsonObject("location").get("file").getAsString());

            Path probe = project.resolve("src/test/extra java/extrafixture/WatchProbe.java");
            Files.deleteIfExists(probe);
            ui.drainEvents();
            try {
                Files.writeString(probe, "package extrafixture; class WatchProbe {}\n");
                List<JsonObject> events = ui.collectReportEvents("testFilesChanged", 15);
                assertTrue(events.stream().anyMatch(event -> event.has("method")
                                && "testFilesChanged".equals(event.get("method").getAsString())
                                && event.getAsJsonObject("params").getAsJsonArray("testFiles")
                                .toString().contains("extra java")), events.toString());
            } finally {
                Files.deleteIfExists(probe);
            }

            String query = "/trace/file?path=" + URLEncoder.encode(
                    source.toString(), StandardCharsets.UTF_8);
            var sourceResponse = ui.get(query);
            assertEquals(200, sourceResponse.statusCode());
            assertTrue(new String(sourceResponse.body(), StandardCharsets.UTF_8)
                    .contains("runsFromAdditionalRoot"));
            String hash = sha1(source.toString());
            assertEquals(200, ui.get("/trace/file/src/" + hash + ".java").statusCode());

            JsonObject openParams = new JsonObject();
            JsonObject location = new JsonObject();
            location.addProperty("file", source.toString());
            location.addProperty("line", 10);
            location.addProperty("column", 5);
            openParams.add("location", location);
            assertFalse(ui.call("open", openParams, 15).has("error"));
            long openDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.isRegularFile(opened) && System.nanoTime() < openDeadline)
                Thread.sleep(100);
            assertTrue(Files.readString(opened).contains(source.toString()));

            ui.drainEvents();
            JsonArray ids = new JsonArray();
            ids.add(ID);
            JsonObject runParams = new JsonObject();
            runParams.add("testIds", ids);
            JsonObject run = ui.call("runTests", runParams, 120);
            assertEquals("passed", run.getAsJsonObject("result").get("status").getAsString());
            List<JsonObject> tele = UiServerFixture.teleEvents(ui.drainEvents());
            assertEquals("passed", UiServerFixture.eventsOfMethod(tele, "onTestEnd").get(0)
                    .getAsJsonObject("params").getAsJsonObject("result").get("status").getAsString());
            assertFalse(UiServerFixture.eventsOfMethod(tele, "onAttach").isEmpty());
        }
    }

    private static String sha1(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
