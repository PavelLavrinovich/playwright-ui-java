package dev.playwrightui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Trace naming and hygiene (TASK6): template-invocation ids collapse to one
 * file, orphan traces of renamed/deleted tests are purged, foreign files in
 * .playwright-ui/traces are never touched.
 */
class TraceStoreTest {

    private static final String PLAIN_ID =
            "[engine:junit-jupiter]/[class:demo.A]/[method:t()]";
    private static final String TEMPLATE_ID =
            "[engine:junit-jupiter]/[class:demo.P]/[test-template:s(int)]";
    private static final String INVOCATION_ID =
            TEMPLATE_ID + "/[test-template-invocation:#2]";

    private static String nameOf(String uniqueId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(uniqueId.getBytes(StandardCharsets.UTF_8)) + ".zip";
    }

    // ---------------- normalize / naming ----------------

    @Test
    void invocationIdCollapsesToTemplateIdSoOneTracePerMethod() {
        assertEquals(TEMPLATE_ID, TraceStore.normalize(INVOCATION_ID));
        assertEquals(PLAIN_ID, TraceStore.normalize(PLAIN_ID));
        assertEquals(nameOf(TEMPLATE_ID), TraceStore.tracePath(INVOCATION_ID).getFileName().toString());
    }

    @Test
    void traceNameRoundTripsToUniqueId() {
        assertEquals(PLAIN_ID, TraceStore.traceIdOf(nameOf(PLAIN_ID)));
        assertEquals(TEMPLATE_ID, TraceStore.traceIdOf(nameOf(TEMPLATE_ID)));
    }

    @Test
    void foreignNamesAreNotOurs() {
        assertNull(TraceStore.traceIdOf("notes.zip"));            // decodes, but not a uniqueId
        assertNull(TraceStore.traceIdOf("report.txt"));           // not a zip
        assertNull(TraceStore.traceIdOf("a.zip"));                // not decodable base64url
        assertNull(TraceStore.traceIdOf("has=pad.zip"));          // padding is not our format
        assertNull(TraceStore.traceIdOf("has space.zip"));        // foreign charset
        assertNull(TraceStore.traceIdOf(".zip"));                 // empty body
        assertNull(TraceStore.traceIdOf(nameOf("README")));       // decodes, no [engine: prefix
    }

    // ---------------- purgeOrphans ----------------

    @Test
    void purgeRemovesOnlyTracesAbsentFromDiscovery(@TempDir Path dir) throws IOException {
        String alive = nameOf(PLAIN_ID);
        String renamed = nameOf("[engine:junit-jupiter]/[class:demo.Renamed]/[method:old()]");
        String foreign = nameOf("not-a-unique-id");
        Files.writeString(dir.resolve(alive), "zip");
        Files.writeString(dir.resolve(renamed), "zip");
        Files.writeString(dir.resolve(foreign), "zip");
        Files.writeString(dir.resolve("notes.txt"), "keep me");
        Files.writeString(dir.resolve("results.zip"), "keep me too");

        TraceStore.purgeOrphans(dir, Set.of(PLAIN_ID));

        assertTrue(Files.exists(dir.resolve(alive)), "trace of a live test must survive");
        assertFalse(Files.exists(dir.resolve(renamed)), "trace of a renamed test must go");
        assertTrue(Files.exists(dir.resolve(foreign)), "name not matching our scheme must survive");
        assertTrue(Files.exists(dir.resolve("notes.txt")), "foreign files must survive");
        assertTrue(Files.exists(dir.resolve("results.zip")), "foreign zips must survive");
    }

    @Test
    void purgeOnMissingDirIsNoop(@TempDir Path dir) {
        TraceStore.purgeOrphans(dir.resolve("traces"), Set.of(PLAIN_ID)); // must not throw
    }

    // ---------------- deleteTrace ----------------

    @Test
    void deleteTraceRemovesTheFileAndToleratesAbsence(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(nameOf(PLAIN_ID));
        Files.writeString(file, "zip");
        TraceStore.deleteTrace(dir, PLAIN_ID);
        assertFalse(Files.exists(file));
        TraceStore.deleteTrace(dir, PLAIN_ID); // second call: no error
    }

    @Test
    void deleteTraceUsesNormalizedName(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(nameOf(TEMPLATE_ID));
        Files.writeString(file, "zip");
        TraceStore.deleteTrace(dir, INVOCATION_ID);
        assertFalse(Files.exists(file), "invocation id must resolve to the method's file");
    }
}
