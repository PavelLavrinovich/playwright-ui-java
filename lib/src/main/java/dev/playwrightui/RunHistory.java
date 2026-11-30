package dev.playwrightui;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

final class RunHistory {
    private static final String SCHEMA = "playwright-ui-java/run-v1";
    private static final Pattern RUN_ID = Pattern.compile(
            "\\d{8}T\\d{6}\\.\\d{3}Z-[0-9a-f]{8}");
    private static final DateTimeFormatter RUN_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final java.util.concurrent.atomic.AtomicLong LAST_RUN_TIME =
            new java.util.concurrent.atomic.AtomicLong();

    private RunHistory() {}

    static Path historyDir(Path projectRoot) {
        return projectRoot.resolve(".playwright-ui").resolve("history");
    }

    static void saveQuietly(Path projectRoot, List<String> selectedIds, String status,
                            JsonArray report) {
        int limit = historyLimit(System.getenv("PWUI_HISTORY_LIMIT"));
        if (limit == 0) return;
        try {
            save(projectRoot, selectedIds, status, report, limit);
        } catch (Exception e) {
            System.err.println("pwui: cannot save run history: " + e);
        }
    }

    private static int historyLimit(String raw) {
        if (raw == null) return 10;
        try {
            int value = Integer.parseInt(raw.trim());
            return value < 0 ? 10 : value;
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    static void save(Path projectRoot, List<String> selectedIds, String status,
                     JsonArray report, int limit) throws IOException {
        if (limit == 0) return;
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0");
        Path history = historyDir(projectRoot);
        long runTime = LAST_RUN_TIME.updateAndGet(previous ->
                Math.max(System.currentTimeMillis(), previous + 1));
        String runId = RUN_TIME.format(Instant.ofEpochMilli(runTime)) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
        Path runDir = history.resolve(runId);
        Path artifacts = runDir.resolve("artifacts");
        Files.createDirectories(artifacts);

        JsonObject run = new JsonObject();
        run.addProperty("schema", SCHEMA);
        run.addProperty("id", runId);
        run.addProperty("status", status);
        long started = startTime(report);
        run.addProperty("startTime", started);
        run.addProperty("startedAt", Instant.ofEpochMilli(started).toString());
        run.addProperty("endTime", System.currentTimeMillis());
        JsonArray selected = new JsonArray();
        selectedIds.forEach(selected::add);
        run.add("selectedTests", selected);

        Map<String, JsonObject> tests = new LinkedHashMap<>();
        for (JsonElement element : report) {
            JsonObject event = element.getAsJsonObject();
            if (!"onTestEnd".equals(event.get("method").getAsString())) continue;
            JsonObject params = event.getAsJsonObject("params");
            JsonObject result = params.getAsJsonObject("result");
            JsonObject test = new JsonObject();
            test.addProperty("testId", params.get("testId").getAsString());
            test.addProperty("status", result.get("status").getAsString());
            test.addProperty("duration", result.get("duration").getAsLong());
            test.add("errors", result.getAsJsonArray("errors").deepCopy());
            test.add("attachments", new JsonArray());
            tests.put(params.get("testId").getAsString(), test);
        }
        for (JsonElement element : report) {
            JsonObject event = element.getAsJsonObject();
            if (!"onAttach".equals(event.get("method").getAsString())) continue;
            JsonObject params = event.getAsJsonObject("params");
            JsonObject test = tests.get(params.get("testId").getAsString());
            if (test == null) continue;
            for (JsonElement attachmentElement : params.getAsJsonArray("attachments")) {
                JsonObject attachment = attachmentElement.getAsJsonObject();
                JsonObject copied = copyAttachment(projectRoot, artifacts,
                        params.get("testId").getAsString(), attachment);
                if (copied != null) test.getAsJsonArray("attachments").add(copied);
            }
        }
        JsonArray testArray = new JsonArray();
        tests.values().forEach(testArray::add);
        run.add("tests", testArray);
        writeJson(runDir.resolve("run.json"), run);

        rotate(history, limit);
        writeIndex(history);
    }

    private static long startTime(JsonArray report) {
        long start = Long.MAX_VALUE;
        for (JsonElement element : report) {
            JsonObject event = element.getAsJsonObject();
            if (!"onTestBegin".equals(event.get("method").getAsString())) continue;
            JsonObject result = event.getAsJsonObject("params").getAsJsonObject("result");
            if (result != null && result.has("startTime")) {
                start = Math.min(start, result.get("startTime").getAsLong());
            }
        }
        return start == Long.MAX_VALUE ? System.currentTimeMillis() : start;
    }

    private static JsonObject copyAttachment(Path projectRoot, Path artifacts, String testId,
                                             JsonObject attachment) throws IOException {
        if (!attachment.has("path")) return null;
        Path source = Path.of(attachment.get("path").getAsString()).normalize();
        if (!source.isAbsolute()) source = projectRoot.resolve(source).normalize();
        Path ownedRoot = projectRoot.resolve(".playwright-ui").normalize();
        if (!source.startsWith(ownedRoot) || !Files.isRegularFile(source)) return null;

        String name = attachment.get("name").getAsString();
        String sourceName = source.getFileName().toString();
        String extension = "";
        int dot = sourceName.lastIndexOf('.');
        if (dot >= 0) extension = sourceName.substring(dot);
        String fileName = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString((testId + "#" + name).getBytes(StandardCharsets.UTF_8)) + extension;
        Path target = artifacts.resolve(fileName);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);

        JsonObject copied = attachment.deepCopy();
        copied.addProperty("path", "artifacts/" + fileName);
        return copied;
    }

    private static void rotate(Path history, int limit) throws IOException {
        List<Path> runs = ownedRuns(history);
        for (int i = 0; i < runs.size() - limit; i++) deleteTree(runs.get(i));
    }

    private static void writeIndex(Path history) throws IOException {
        JsonArray runs = new JsonArray();
        List<Path> owned = ownedRuns(history);
        for (int i = owned.size() - 1; i >= 0; i--) {
            Path runDir = owned.get(i);
            JsonObject run = readRun(runDir);
            JsonObject summary = new JsonObject();
            summary.addProperty("id", run.get("id").getAsString());
            summary.addProperty("startedAt", run.get("startedAt").getAsString());
            summary.addProperty("status", run.get("status").getAsString());
            summary.addProperty("path", runDir.getFileName() + "/run.json");
            runs.add(summary);
        }
        JsonObject index = new JsonObject();
        index.add("runs", runs);
        writeJson(history.resolve("index.json"), index);
    }

    private static List<Path> ownedRuns(Path history) throws IOException {
        if (!Files.isDirectory(history)) return new ArrayList<>();
        List<Path> runs = new ArrayList<>();
        try (Stream<Path> paths = Files.list(history)) {
            paths.filter(Files::isDirectory)
                    .filter(path -> RUN_ID.matcher(path.getFileName().toString()).matches())
                    .filter(path -> readRun(path) != null)
                    .forEach(runs::add);
        }
        runs.sort(Comparator.comparing(path -> path.getFileName().toString()));
        return runs;
    }

    private static JsonObject readRun(Path runDir) {
        try {
            Path file = runDir.resolve("run.json");
            if (!Files.isRegularFile(file)) return null;
            JsonObject run = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return run.has("schema") && SCHEMA.equals(run.get("schema").getAsString()) ? run : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeJson(Path target, JsonObject json) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temporary, new GsonBuilder().setPrettyPrinting().create().toJson(json),
                StandardCharsets.UTF_8);
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
