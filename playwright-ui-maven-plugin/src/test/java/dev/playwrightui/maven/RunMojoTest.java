package dev.playwrightui.maven;

import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunMojoTest {
    @Test
    void usesActualMavenCompileAndTestCompileRoots() {
        MavenProject project = new MavenProject();
        project.getCompileSourceRoots().clear();
        project.getTestCompileSourceRoots().clear();
        project.addCompileSourceRoot("src/main/java");
        project.addTestCompileSourceRoot("src/test/java");
        project.addTestCompileSourceRoot("build/generated-test-sources/acceptance tests");
        List<String> command = new ArrayList<>();

        RunMojo.appendSourceRoots(command, project);

        assertEquals(List.of(
                "--test-source-root", project.getTestCompileSourceRoots().get(0),
                "--test-source-root", project.getTestCompileSourceRoots().get(1),
                "--main-source-root", project.getCompileSourceRoots().get(0)), command);
    }
}
