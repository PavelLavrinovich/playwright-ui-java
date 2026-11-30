package dev.playwrightui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceRootsTest {
    @TempDir
    Path project;

    @Test
    void defaultsRemainCompatible() {
        SourceRoots roots = SourceRoots.defaults(project);
        assertEquals(project.resolve("src/test/java"), roots.testRoots().get(0));
        assertEquals(Path.of("src/test/java").toString(), roots.testDir());
    }

    @Test
    void customRootWithSpacesIsNormalizedAndSelectsExistingSource() throws Exception {
        Path first = Files.createDirectories(project.resolve("src/test/first"));
        Path second = Files.createDirectories(project.resolve("src/test/extra java"));
        Path source = second.resolve("example/GeneratedTest.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class GeneratedTest {}");
        SourceRoots roots = new SourceRoots.Builder(project)
                .addTest("src/test/first")
                .addTest("src/test/extra java/./nested/..")
                .addMain("src/main/java")
                .build();

        assertEquals(Path.of("src/test/extra java/example/GeneratedTest.java").toString(),
                roots.testSource("example/GeneratedTest.java"));
        assertEquals(List.of(first, second), roots.testRoots());
    }

    @Test
    void externalRootRequiresExplicitOptInRegardlessOfArgumentOrder() {
        Path external = project.getParent().resolve("external-source-root").normalize();
        assertThrows(IllegalArgumentException.class,
                () -> new SourceRoots.Builder(project).addTest(external.toString()).build());

        SourceRoots roots = new SourceRoots.Builder(project)
                .addTest(external.toString())
                .allowExternal()
                .build();
        assertEquals(external, roots.testRoots().get(0));
        assertTrue(roots.runnerArgs().contains("--allow-external-source-roots"));
    }

    @Test
    void runnerArgumentsPreserveEveryRootAsOneValue() {
        SourceRoots roots = new SourceRoots.Builder(project)
                .addTest("src/test/extra java")
                .addMain("src/main/java")
                .build();
        List<String> args = new ArrayList<>(roots.runnerArgs());
        int value = args.indexOf("--test-source-root") + 1;
        assertEquals(project.resolve("src/test/extra java").toString(), args.get(value));
    }
}
