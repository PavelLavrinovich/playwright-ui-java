package dev.playwrightui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunHistoryTest {
    private static final String TEST_ID =
            "[engine:junit-jupiter]/[class:demo.A]/[method:t()]";

    @Test
    void snapshotsSurviveLatestDeletionAndRotationRemovesOnlyOldest(@TempDir Path root)
            throws Exception {
        JsonArray firstReport = report(root, "first");
        RunHistory.save(root, List.of(TEST_ID), "failed", firstReport, 2);
        Path firstRun = ownedRuns(root).get(0);
        Path firstArtifact = artifact(firstRun);
        assertEquals("first", Files.readString(firstArtifact));

        Files.deleteIfExists(TraceStore.traceFile(root.resolve(TraceStore.tracesDir()), TEST_ID));
        assertTrue(Files.exists(firstArtifact), "history does not depend on the latest trace");

        RunHistory.save(root, List.of(TEST_ID), "failed", report(root, "second"), 2);
        Path secondRun = ownedRuns(root).get(1);
        Path foreignDir = RunHistory.historyDir(root).resolve("customer-data");
        Files.createDirectories(foreignDir);
        Files.writeString(foreignDir.resolve("notes.txt"), "keep");
        Files.writeString(RunHistory.historyDir(root).resolve("foreign.txt"), "keep");
        RunHistory.save(root, List.of(TEST_ID), "failed", report(root, "third"), 2);

        List<Path> runs = ownedRuns(root);
        assertEquals(2, runs.size());
        assertFalse(Files.exists(firstRun), "the oldest run is rotated");
        assertTrue(Files.exists(secondRun));
        assertEquals("second", Files.readString(artifact(runs.get(0))));
        assertEquals("third", Files.readString(artifact(runs.get(1))));
        assertTrue(Files.exists(foreignDir.resolve("notes.txt")));
        assertTrue(Files.exists(RunHistory.historyDir(root).resolve("foreign.txt")));

        JsonObject index = read(RunHistory.historyDir(root).resolve("index.json"));
        assertEquals(2, index.getAsJsonArray("runs").size());
    }

    @Test
    void corruptedAndForeignEntriesDoNotBlockSaving(@TempDir Path root) throws Exception {
        Path history = RunHistory.historyDir(root);
        Path malformed = history.resolve("20260101T000000.000Z-deadbeef");
        Files.createDirectories(malformed);
        Files.writeString(malformed.resolve("run.json"), "not json");
        Files.writeString(history.resolve("index.json"), "corrupted");

        RunHistory.save(root, List.of(TEST_ID), "failed", report(root, "current"), 2);

        assertEquals(1, ownedRuns(root).size());
        assertEquals("current", Files.readString(artifact(ownedRuns(root).get(0))));
        assertTrue(Files.exists(malformed.resolve("run.json")),
                "an unrecognized directory is not deleted");
        assertEquals(1, read(history.resolve("index.json")).getAsJsonArray("runs").size());
    }

    @Test
    void zeroLimitDisablesHistory(@TempDir Path root) throws Exception {
        RunHistory.save(root, List.of(TEST_ID), "failed", report(root, "none"), 0);
        assertFalse(Files.exists(RunHistory.historyDir(root)));
    }

    private static JsonArray report(Path root, String contents) throws IOException {
        Path trace = TraceStore.traceFile(root.resolve(TraceStore.tracesDir()), TEST_ID);
        Files.createDirectories(trace.getParent());
        Files.writeString(trace, contents);

        JsonArray report = new JsonArray();
        JsonObject begin = new JsonObject();
        begin.addProperty("method", "onTestBegin");
        JsonObject beginParams = new JsonObject();
        beginParams.addProperty("testId", TEST_ID);
        JsonObject start = new JsonObject();
        start.addProperty("startTime", System.currentTimeMillis());
        beginParams.add("result", start);
        begin.add("params", beginParams);
        report.add(begin);

        JsonObject end = new JsonObject();
        end.addProperty("method", "onTestEnd");
        JsonObject endParams = new JsonObject();
        endParams.addProperty("testId", TEST_ID);
        JsonObject result = new JsonObject();
        result.addProperty("status", "failed");
        result.addProperty("duration", 12);
        JsonArray errors = new JsonArray();
        JsonObject error = new JsonObject();
        error.addProperty("message", "expected failure");
        errors.add(error);
        result.add("errors", errors);
        endParams.add("result", result);
        end.add("params", endParams);
        report.add(end);

        JsonObject attach = new JsonObject();
        attach.addProperty("method", "onAttach");
        JsonObject attachParams = new JsonObject();
        attachParams.addProperty("testId", TEST_ID);
        JsonArray attachments = new JsonArray();
        JsonObject traceAttachment = new JsonObject();
        traceAttachment.addProperty("name", "trace");
        traceAttachment.addProperty("contentType", "application/zip");
        traceAttachment.addProperty("path", trace.toAbsolutePath().toString());
        attachments.add(traceAttachment);
        attachParams.add("attachments", attachments);
        attach.add("params", attachParams);
        report.add(attach);
        return report;
    }

    private static Path artifact(Path runDir) throws IOException {
        JsonObject run = read(runDir.resolve("run.json"));
        assertEquals("playwright-ui-java/run-v1", run.get("schema").getAsString());
        assertEquals(TEST_ID, run.getAsJsonArray("selectedTests").get(0).getAsString());
        JsonObject test = run.getAsJsonArray("tests").get(0).getAsJsonObject();
        assertEquals("failed", test.get("status").getAsString());
        assertEquals("expected failure", test.getAsJsonArray("errors").get(0)
                .getAsJsonObject().get("message").getAsString());
        String relative = test.getAsJsonArray("attachments").get(0).getAsJsonObject()
                .get("path").getAsString();
        return runDir.resolve(relative).normalize();
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static List<Path> ownedRuns(Path root) throws IOException {
        try (Stream<Path> paths = Files.list(RunHistory.historyDir(root))) {
            return paths.filter(Files::isDirectory)
                    .filter(path -> {
                        try {
                            return read(path.resolve("run.json")).has("schema");
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .sorted().toList();
        }
    }
}
