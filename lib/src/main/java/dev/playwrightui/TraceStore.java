package dev.playwrightui;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Set;
import java.util.stream.Stream;

/** Trace file convention shared by the JUnit extension and the runner. */
public final class TraceStore {

    private TraceStore() {}

    public static Path tracesDir() {
        return Paths.get(".playwright-ui", "traces");
    }

    public static Path screenshotsDir() {
        return Paths.get(".playwright-ui", "screenshots");
    }

    public static Path videosDir() {
        return Paths.get(".playwright-ui", "videos");
    }

    /** Deterministic trace path for a test's JUnit UniqueId. */
    public static Path tracePath(String uniqueId) {
        return traceFile(tracesDir(), uniqueId);
    }

    /**
     * Trace file for a uniqueId inside an explicit traces dir — the server
     * resolves it against the project root because its own cwd may differ
     * from the cwd of the child JVM that writes the zips.
     */
    public static Path traceFile(Path tracesDirectory, String uniqueId) {
        String safe = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(uniqueId.getBytes(StandardCharsets.UTF_8));
        return tracesDirectory.resolve(safe + ".zip");
    }

    public static Path screenshotPath(String uniqueId) {
        return artifactFile(screenshotsDir(), uniqueId, ".png");
    }

    public static Path videoPath(String uniqueId) {
        return artifactFile(videosDir(), uniqueId, ".webm");
    }

    static Path videoRecordingDir(String uniqueId) {
        return videosDir().resolve("raw").resolve(encodedId(uniqueId));
    }

    private static Path artifactFile(Path directory, String uniqueId, String extension) {
        return directory.resolve(encodedId(uniqueId) + extension);
    }

    private static String encodedId(String uniqueId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(uniqueId.getBytes(StandardCharsets.UTF_8));
    }

    /** Existing trace for the test, or null. */
    public static Path findTrace(String uniqueId) {
        Path p = tracePath(uniqueId);
        return Files.isRegularFile(p) ? p.toAbsolutePath() : null;
    }

    /** Full JUnit uniqueId is the trace identity, including invocation/dynamic segments. */
    public static String normalize(String uniqueId) {
        return uniqueId;
    }

    /** Deletes the test's trace file if present; failures are logged, never thrown. */
    public static void deleteTrace(Path tracesDirectory, String uniqueId) {
        deleteQuietly(traceFile(tracesDirectory, uniqueId));
    }

    static void deleteScreenshot(Path screenshotsDirectory, String uniqueId) {
        deleteQuietly(artifactFile(screenshotsDirectory, uniqueId, ".png"));
    }

    static void deleteVideo(Path videosDirectory, String uniqueId) {
        deleteQuietly(artifactFile(videosDirectory, uniqueId, ".webm"));
        deleteVideoRecording(videosDirectory, uniqueId);
    }

    static void deleteVideoRecording(Path videosDirectory, String uniqueId) {
        Path raw = videosDirectory.resolve("raw").resolve(encodedId(uniqueId));
        if (!Files.isDirectory(raw)) return;
        try (Stream<Path> paths = Files.walk(raw)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        } catch (IOException e) {
            System.err.println("pwui: cannot delete " + raw + ": " + e);
        }
    }

    /**
     * Removes trace files whose name decodes to a JUnit uniqueId that is not in
     * {@code aliveIds} — traces of renamed/deleted tests. Files that do not
     * match our naming scheme (base64url of a JUnit uniqueId + ".zip") are
     * left alone; deletion errors are logged, never thrown.
     */
    public static void purgeOrphans(Path tracesDirectory, Set<String> aliveIds) {
        purgeOrphans(tracesDirectory, aliveIds, ".zip");
    }

    static void purgeOrphans(Path directory, Set<String> aliveIds, String extension) {
        if (!Files.isDirectory(directory)) return;
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(Files::isRegularFile).forEach(f -> {
                String id = artifactIdOf(f.getFileName().toString(), extension);
                if (id != null && !aliveIds.contains(id)) deleteQuietly(f);
            });
        } catch (IOException e) {
            System.err.println("pwui: artifact purge failed: " + e);
        }
    }

    static void purgeVideoRecordingOrphans(Path videosDirectory, Set<String> aliveIds) {
        Path raw = videosDirectory.resolve("raw");
        if (!Files.isDirectory(raw)) return;
        try (Stream<Path> files = Files.list(raw)) {
            files.filter(Files::isDirectory).forEach(directory -> {
                String id = artifactIdOf(directory.getFileName().toString(), "");
                if (id != null && !aliveIds.contains(id))
                    deleteVideoRecording(videosDirectory, id);
            });
        } catch (IOException e) {
            System.err.println("pwui: video purge failed: " + e);
        }
    }

    /** File name → uniqueId, or null when the file is not a trace of ours. */
    static String traceIdOf(String fileName) {
        return artifactIdOf(fileName, ".zip");
    }

    private static String artifactIdOf(String fileName, String extension) {
        if (!fileName.endsWith(extension)) return null;
        String base = fileName.substring(0, fileName.length() - extension.length());
        if (base.isEmpty() || !base.matches("[A-Za-z0-9_-]+")) return null;
        byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(base);
        } catch (IllegalArgumentException e) {
            return null;
        }
        try {
            String id = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(decoded)).toString();
            return id.startsWith("[engine:") ? id : null;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            System.err.println("pwui: cannot delete " + file + ": " + e);
        }
    }
}
