package dev.playwrightui;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectUniqueId;

/**
 * Child-JVM entry point: discovers and runs JUnit tests, streaming
 * teleReporter JsonEvents to stdout as "PWUI {json}" lines.
 *
 *   RunnerMain --list &lt;package&gt;
 *   RunnerMain --run  &lt;file-with-uniqueIds&gt;
 *
 * Ends with {"method":"__done","params":{"status":"passed|failed"}}.
 * Test output (System.out/err) is captured and forwarded as onStdIO events.
 */
public class RunnerMain {
    private static final String TEST_DIR = "src/test/java";

    private static PrintStream realOut;
    private static final Launcher launcher = LauncherFactory.create();

    public static void main(String[] args) throws IOException {
        // stopTests kills this JVM: on SIGTERM (Linux/Mac destroy()) the hook
        // still runs and closes browsers the JUnit store never got to close —
        // no browser left behind. On normal exit the store closes them first
        // and the hook is a no-op.
        Runtime.getRuntime().addShutdownHook(
                new Thread(PlaywrightUiExtension::closeOpenBrowsers, "pwui-close-browsers"));
        realOut = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        hijackStdio();

        String status;
        if ("--list".equals(args[0])) {
            emitListReport(args[1]);
            status = "passed";
        } else if ("--run".equals(args[0])) {
            status = run(Files.readAllLines(Path.of(args[1])), args[2]);
        } else {
            throw new IllegalArgumentException("usage: --list <package> | --run <idsFile>");
        }

        JsonObject params = new JsonObject();
        params.addProperty("status", status);
        emit("__done", params);
        System.exit(0);
    }

    // ---------------- list ----------------

    private static void emitListReport(String packageName) {
        emitListReport(packageName, null);
    }

    private static void emitListReport(String packageName, java.util.Set<String> selectedIds) {
        JsonObject config = new JsonObject();
        config.addProperty("configFile", "");
        config.addProperty("rootDir", Paths.get("").toAbsolutePath().toString());
        config.addProperty("version", playwrightVersion());
        config.addProperty("workers", 4);
        config.addProperty("globalTimeout", 0);
        config.addProperty("maxFailures", 0);
        config.add("metadata", new JsonObject());
        config.add("globalSetup", JsonNull.INSTANCE);
        config.add("globalTeardown", JsonNull.INSTANCE);
        config.add("shard", JsonNull.INSTANCE);
        JsonObject configParams = new JsonObject();
        configParams.add("config", config);
        emit("onConfigure", configParams);

        TestPlan plan = launcher.discover(LauncherDiscoveryRequestBuilder.request()
                .selectors(selectPackage(packageName)).build());

        Map<String, JsonObject> fileSuites = new LinkedHashMap<>();
        Map<String, String[]> sourceLinesCache = new HashMap<>();
        for (TestIdentifier root : plan.getRoots())
            collect(plan, root, fileSuites, sourceLinesCache);

        JsonObject project = new JsonObject();
        project.addProperty("name", "junit");
        for (String k : new String[]{"grep", "grepInvert", "testIgnore", "testMatch", "dependencies"})
            project.add(k, new JsonArray());
        project.add("metadata", new JsonObject());
        project.addProperty("snapshotDir", "snapshots");
        project.addProperty("outputDir", "target");
        project.addProperty("testDir", TEST_DIR);
        project.addProperty("repeatEach", 1);
        project.addProperty("retries", 0);
        project.addProperty("timeout", 30000);
        project.add("use", new JsonObject());
        JsonArray suites = new JsonArray();
        for (JsonObject suite : fileSuites.values()) {
            JsonArray entries = new JsonArray();
            for (var entry : suite.getAsJsonArray("entries")) {
                JsonObject test = entry.getAsJsonObject();
                if (selectedIds == null || selectedIds.contains(test.get("testId").getAsString()))
                    entries.add(test);
            }
            if (entries.size() > 0) {
                suite.add("entries", entries);
                suites.add(suite);
            }
        }
        project.add("suites", suites);
        JsonObject projectParams = new JsonObject();
        projectParams.add("project", project);
        emit("onProject", projectParams);

        emit("onBegin", null);
        JsonObject endResult = new JsonObject();
        endResult.addProperty("status", "passed");
        endResult.addProperty("startTime", System.currentTimeMillis());
        endResult.addProperty("duration", 0);
        JsonObject onEnd = new JsonObject();
        onEnd.add("result", endResult);
        emit("onEnd", onEnd);
    }

    private static void collect(TestPlan plan, TestIdentifier id, Map<String, JsonObject> fileSuites,
                                Map<String, String[]> sourceLinesCache) {
        if (id.isTest()) {
            addTestNode(id, fileSuites, sourceLinesCache);
            return;
        }
        if (isTemplateContainer(id)) {
            // @ParameterizedTest / @RepeatedTest: expose the method as ONE node;
            // invocations only exist at execute time and are not walked here
            addTestNode(id, fileSuites, sourceLinesCache);
            return;
        }
        for (TestIdentifier child : plan.getChildren(id))
            collect(plan, child, fileSuites, sourceLinesCache);
    }

    /**
     * A test-template container (@ParameterizedTest, @RepeatedTest): not a test
     * by itself, identified by the {@code [test-template:} uniqueId segment
     * with a MethodSource. Checked by uniqueId string so junit-jupiter-params
     * may legally be absent from the classpath.
     */
    static boolean isTemplateContainer(TestIdentifier id) {
        return !id.isTest()
                && id.getUniqueId().contains("[test-template:")
                && id.getSource().orElse(null) instanceof MethodSource;
    }

    /** Trims invocation suffix: {@code .../[test-template:x]/[test-template-invocation:#2]} → template id. */
    static String normalizeUniqueId(String id) {
        return TraceStore.normalize(id);
    }

    private static void addTestNode(TestIdentifier id, Map<String, JsonObject> fileSuites,
                                    Map<String, String[]> sourceLinesCache) {
        String file = sourceFile(id);
        JsonObject suite = fileSuites.computeIfAbsent(file, RunnerMain::fileSuite);
        JsonObject test = new JsonObject();
        test.addProperty("testId", id.getUniqueId());
        test.addProperty("title", id.getDisplayName());
        JsonObject loc = new JsonObject();
        loc.addProperty("file", file); // relative native path — see sourceFile()
        loc.addProperty("line", testLine(id, file, sourceLinesCache));
        loc.addProperty("column", 1);
        test.add("location", loc);
        test.addProperty("retries", 0);
        test.addProperty("repeatEachIndex", 0);
        test.add("tags", new JsonArray());
        suite.getAsJsonArray("entries").add(test);
    }

    // ---------------- source line resolution (TASK2) ----------------

    /** Declaration line of the test method, or 1 when the source is unavailable. */
    private static int testLine(TestIdentifier id, String file, Map<String, String[]> sourceLinesCache) {
        if (!(id.getSource().orElse(null) instanceof MethodSource ms)) return 1;
        String methodName = ms.getMethodName();
        if (methodName == null || methodName.isBlank()) return 1;
        String paramTypes = ms.getMethodParameterTypes();
        String[] lines = sourceLines(file, sourceLinesCache);
        if (lines.length == 0) return 1;
        int expectedArgs = paramTypes.isBlank() ? 0 : paramTypes.split(",").length;
        List<String> expectedSimple = new ArrayList<>();
        if (!paramTypes.isBlank()) {
            for (String t : paramTypes.split(",")) {
                String simple = t.trim();
                int dot = simple.lastIndexOf('.');
                expectedSimple.add(dot >= 0 ? simple.substring(dot + 1) : simple);
            }
        }
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!looksLikeDeclaration(line, methodName)) continue;
            if (!argsMatch(line, methodName, expectedArgs, expectedSimple)) continue;
            return i + 1; // 1-based
        }
        return 1;
    }

    private static String[] sourceLines(String file, Map<String, String[]> sourceLinesCache) {
        return sourceLinesCache.computeIfAbsent(file, f -> {
            Path path = Paths.get(f);
            if (!Files.isRegularFile(path)) return new String[0];
            try {
                return Files.readAllLines(path, StandardCharsets.UTF_8).toArray(new String[0]);
            } catch (IOException e) {
                return new String[0];
            }
        });
    }

    /**
     * Heuristic: a declaration line contains {@code methodName(}, does not end
     * with {@code ;}, has no {@code =} before the name and is not a call-like
     * prefix (return / assert / this. / super.).
     */
    private static boolean looksLikeDeclaration(String line, String methodName) {
        int idx = line.indexOf(methodName + "(");
        if (idx < 0) return false;
        String before = line.substring(0, idx);
        if (before.contains("=")) return false;
        String stripped = before.strip();
        if (stripped.endsWith("return") || stripped.endsWith("assert")
                || stripped.endsWith("this.") || stripped.endsWith("super."))
            return false;
        return !line.endsWith(";");
    }

    /** True when the signature's argument count/types match the expected ones. */
    private static boolean argsMatch(String line, String methodName, int expectedArgs,
                                     List<String> expectedSimple) {
        int nameIdx = line.indexOf(methodName + "(");
        if (nameIdx < 0) return false;
        int open = nameIdx + methodName.length();
        int close = line.indexOf(')', open + 1);
        if (close < 0) return expectedArgs == 0;
        String inside = line.substring(open + 1, close).trim();
        if (inside.isEmpty()) return expectedArgs == 0;
        String[] parts = inside.split(",");
        if (parts.length != expectedArgs) return false;
        if (expectedSimple.isEmpty()) return true; // count is enough when types unknown
        for (int i = 0; i < parts.length; i++) {
            // actual param is "int a" / "java.lang.String s" — type before the variable name
            String actual = parts[i].trim();
            int lastSpace = actual.lastIndexOf(' ');
            String typePart = lastSpace > 0 ? actual.substring(0, lastSpace) : actual;
            int dot = typePart.lastIndexOf('.');
            String simple = dot >= 0 ? typePart.substring(dot + 1) : typePart;
            if (i < expectedSimple.size() && !expectedSimple.get(i).equals(simple)) return false;
        }
        return true;
    }

    private static JsonObject fileSuite(String file) {
        JsonObject suite = new JsonObject();
        suite.addProperty("title", displayPath(file));
        JsonObject loc = new JsonObject();
        loc.addProperty("file", file);
        loc.addProperty("line", 1);
        loc.addProperty("column", 1);
        suite.add("location", loc);
        suite.add("entries", new JsonArray());
        return suite;
    }

    /**
     * Project-relative path with native separators. uiMode joins rootDir with
     * location.file segment-by-segment via resolvePath(pathSeparator); a
     * relative native path then hashes (sha1 → src/&lt;sha&gt;.java) to the same
     * string the driver recorded from stack frames — so the Source tab hits
     * trace.zip on the first try instead of 404-falling-back.
     */
    private static String sourceFile(TestIdentifier id) {
        TestSource source = id.getSource().orElse(null);
        String className = null;
        if (source instanceof MethodSource ms)
            className = ms.getClassName();
        else if (source instanceof ClassSource cs)
            className = cs.getClassName();
        if (className == null) return "unknown";
        return Paths.get("src", "test", "java",
                className.replace('.', File.separatorChar) + ".java").toString();
    }

    /** Forward-slash relative path for tree titles. */
    private static String displayPath(String file) {
        return file.replace(File.separatorChar, '/');
    }

    // ---------------- run ----------------

    private static String run(List<String> uniqueIds, String testsPackage) {
        // the UI counts the run total from these
        emitListReport(testsPackage, new java.util.HashSet<>(uniqueIds));

        List<DiscoverySelector> selectors = uniqueIds.stream()
                .map(id -> (DiscoverySelector) selectUniqueId(id))
                .toList();
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectors).build();

        boolean[] failed = {false};
        Map<String, String> resultIds = new HashMap<>(); // normalized id → result id
        Map<String, String> lastInvocationIds = new HashMap<>();
        java.util.Set<String> ended = new java.util.HashSet<>(); // ids with an emitted onTestEnd
        launcher.execute(request, new TestExecutionListener() {
            @Override public void executionStarted(TestIdentifier id) {
                if (!id.isTest()) return;
                // invocations map onto their template method — one begin per method
                String nid = normalizeUniqueId(id.getUniqueId());
                if (resultIds.containsKey(nid)) return;
                String resultId = "run-" + System.nanoTime();
                resultIds.put(nid, resultId);
                JsonObject start = new JsonObject();
                start.addProperty("id", resultId);
                start.addProperty("retry", 0);
                start.addProperty("workerIndex", 0);
                start.addProperty("parallelIndex", 0);
                start.addProperty("startTime", System.currentTimeMillis());
                JsonObject params = new JsonObject();
                params.addProperty("testId", nid);
                params.add("result", start);
                emit("onTestBegin", params);
            }

            @Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (!id.isTest()) return;
                String uid = id.getUniqueId();
                String nid = normalizeUniqueId(uid);
                String resultId = resultIds.get(nid);
                if (resultId == null) return;
                String status = switch (result.getStatus()) {
                    case SUCCESSFUL -> "passed";
                    case FAILED -> "failed";
                    case ABORTED -> "skipped";
                };
                if (result.getStatus() == TestExecutionResult.Status.FAILED) failed[0] = true;

                // For @ParameterizedTest invocations only failures are emitted;
                // all-passed methods are backfilled as passed after execute()
                boolean isInvocation = !nid.equals(uid);
                if (isInvocation) {
                    lastInvocationIds.put(nid, uid);
                    if (result.getStatus() != TestExecutionResult.Status.FAILED) return;
                }

                JsonObject testEnd = new JsonObject();
                testEnd.addProperty("testId", nid);
                testEnd.addProperty("expectedStatus", "passed");
                testEnd.addProperty("timeout", 30000);
                testEnd.add("annotations", new JsonArray());
                JsonObject resultEnd = new JsonObject();
                resultEnd.addProperty("id", resultId);
                resultEnd.addProperty("duration", 0);
                resultEnd.addProperty("status", status);
                JsonArray errors = new JsonArray();
                result.getThrowable().ifPresent(t -> errors.add(errorJson(t, id, testsPackage)));
                resultEnd.add("errors", errors);
                JsonObject params = new JsonObject();
                params.add("test", testEnd);
                params.addProperty("testId", nid);
                params.add("result", resultEnd);
                emit("onTestEnd", params);
                ended.add(nid);
                attachTrace(nid, resultId, uid);
            }
        });

        // methods (templates) whose invocations all passed never got an onTestEnd
        resultIds.forEach((nid, resultId) -> {
            if (ended.contains(nid)) return;
            JsonObject testEnd = new JsonObject();
            testEnd.addProperty("testId", nid);
            testEnd.addProperty("expectedStatus", "passed");
            testEnd.addProperty("timeout", 30000);
            testEnd.add("annotations", new JsonArray());
            JsonObject resultEnd = new JsonObject();
            resultEnd.addProperty("id", resultId);
            resultEnd.addProperty("duration", 0);
            resultEnd.addProperty("status", "passed");
            resultEnd.add("errors", new JsonArray());
            JsonObject params = new JsonObject();
            params.add("test", testEnd);
            params.addProperty("testId", nid);
            params.add("result", resultEnd);
            emit("onTestEnd", params);
            attachTrace(nid, resultId, lastInvocationIds.getOrDefault(nid, nid));
        });
        return failed[0] ? "failed" : "passed";
    }

    static JsonObject errorJson(Throwable throwable, TestIdentifier id, String testsPackage) {
        JsonObject error = new JsonObject();
        error.addProperty("message", throwable.toString());
        StringWriter stack = new StringWriter();
        throwable.printStackTrace(new PrintWriter(stack));
        error.addProperty("stack", stack.toString());

        String file = sourceFile(id);
        int line = testLine(id, file, new HashMap<>());
        String packagePrefix = testsPackage + ".";
        for (StackTraceElement frame : throwable.getStackTrace()) {
            if (!frame.getClassName().startsWith(packagePrefix)
                    || frame.getFileName() == null || frame.getLineNumber() < 1) continue;
            String packageName = frame.getClassName().contains(".")
                    ? frame.getClassName().substring(0, frame.getClassName().lastIndexOf('.')) : "";
            file = Paths.get("src", "test", "java",
                    packageName.replace('.', File.separatorChar) + File.separator + frame.getFileName()).toString();
            line = frame.getLineNumber();
            break;
        }
        JsonObject location = new JsonObject();
        location.addProperty("file", file);
        location.addProperty("line", line);
        location.addProperty("column", 1);
        error.add("location", location);
        return error;
    }

    private static void attachTrace(String testId, String resultId, String traceId) {
        Path trace = TraceStore.findTrace(traceId);
        if (trace == null) trace = TraceStore.findTrace(testId);
        if (trace == null) return;
        JsonObject attach = new JsonObject();
        attach.addProperty("name", "trace");
        attach.addProperty("contentType", "application/zip");
        attach.addProperty("path", trace.toString());
        JsonArray attachments = new JsonArray();
        attachments.add(attach);
        JsonObject attachParams = new JsonObject();
        attachParams.addProperty("testId", testId);
        attachParams.addProperty("resultId", resultId);
        attachParams.add("attachments", attachments);
        emit("onAttach", attachParams);
    }

    // ---------------- plumbing ----------------

    private static synchronized void emit(String method, JsonObject params) {
        JsonObject e = new JsonObject();
        e.addProperty("method", method);
        if (params != null) e.add("params", params);
        realOut.println(UiServer.EVENT_PREFIX + e);
        realOut.flush();
    }

    /** Redirects System.out/err into PWUI onStdIO events so tests can't corrupt the protocol. */
    private static void hijackStdio() {
        PrintStream jsonStdOut = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8) {
            @Override public void println(String x) { emitStdio("stdout", x); }
            @Override public void print(String s) { emitStdio("stdout", s); }
        };
        System.setOut(jsonStdOut);
        System.setErr(new PrintStream(new java.io.ByteArrayOutputStream()) {
            @Override public void println(String x) { emitStdio("stderr", x); }
            @Override public void print(String s) { emitStdio("stderr", s); }
        });
    }

    private static void emitStdio(String type, String text) {
        JsonObject params = new JsonObject();
        params.addProperty("type", type);
        params.addProperty("data", text + "\n");
        params.addProperty("isBase64", false);
        emit("onStdIO", params);
    }

    private static String playwrightVersion() {
        try {
            String v = com.microsoft.playwright.Playwright.class.getPackage().getImplementationVersion();
            return v != null ? v : "unknown";
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
