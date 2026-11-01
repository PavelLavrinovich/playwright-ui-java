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
                .encodeToString(normalize(uniqueId).getBytes(StandardCharsets.UTF_8));
        return tracesDirectory.resolve(safe + ".zip");
    }

    /** Existing trace for the test, or null. */
    public static Path findTrace(String uniqueId) {
        Path p = tracePath(uniqueId);
        return Files.isRegularFile(p) ? p.toAbsolutePath() : null;
    }

    /**
     * Trims a test-template invocation suffix so all invocations of one
     * {@code @ParameterizedTest}/{@code @RepeatedTest} method share a single trace file:
     * {@code .../[test-template:x]/[test-template-invocation:#2]} → template id.
     * Plain test ids pass through unchanged.
     */
    public static String normalize(String uniqueId) {
        int i = uniqueId.indexOf("/[test-template-invocation:");
        return i >= 0 ? uniqueId.substring(0, i) : uniqueId;
    }

    /** Deletes the test's trace file if present; failures are logged, never thrown. */
    public static void deleteTrace(Path tracesDirectory, String uniqueId) {
        deleteQuietly(traceFile(tracesDirectory, uniqueId));
    }

    /**
     * Removes trace files whose name decodes to a JUnit uniqueId that is not in
     * {@code aliveIds} — traces of renamed/deleted tests. Files that do not
     * match our naming scheme (base64url of a JUnit uniqueId + ".zip") are
     * left alone; deletion errors are logged, never thrown.
     */
    public static void purgeOrphans(Path tracesDirectory, Set<String> aliveIds) {
        if (!Files.isDirectory(tracesDirectory)) return;
        try (Stream<Path> files = Files.list(tracesDirectory)) {
            files.filter(Files::isRegularFile).forEach(f -> {
                String id = traceIdOf(f.getFileName().toString());
                if (id != null && !aliveIds.contains(id)) deleteQuietly(f);
            });
        } catch (IOException e) {
            System.err.println("pwui: traces purge failed: " + e);
        }
    }

    /** File name → uniqueId, or null when the file is not a trace of ours. */
    static String traceIdOf(String fileName) {
        if (!fileName.endsWith(".zip")) return null;
        String base = fileName.substring(0, fileName.length() - ".zip".length());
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
