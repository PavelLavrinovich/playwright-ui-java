package dev.playwrightui.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Mojo(name = "run", requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
public final class RunMojo extends AbstractMojo {
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${plugin.artifacts}", readonly = true, required = true)
    private List<Artifact> pluginArtifacts;

    @Parameter(property = "playwright-ui.package", defaultValue = "")
    private String testsPackage;

    @Parameter(property = "playwright-ui.port", defaultValue = "0")
    private int port;

    @Parameter(property = "playwright-ui.noOpen", defaultValue = "false")
    private boolean noOpen;

    @Parameter(property = "playwright-ui.openCmd", defaultValue = "")
    private String openCmd;

    @Parameter(property = "playwright-ui.noAutoCompile", defaultValue = "false")
    private boolean noAutoCompile;

    @Parameter(property = "playwright-ui.allowExternalSourceRoots", defaultValue = "false")
    private boolean allowExternalSourceRoots;

    @Override
    public void execute() throws MojoExecutionException {
        String selectedPackage = testsPackage == null ? "" : testsPackage.trim();
        if (selectedPackage.isEmpty()) {
            getLog().warn("playwright-ui.package is not set; discovering tests from the entire project");
        }

        List<String> command = new ArrayList<>();
        command.add(javaBin());
        command.add("-cp");
        command.add(buildClasspath());
        command.add("dev.playwrightui.Main");
        command.add("--package");
        command.add(selectedPackage);
        command.add("--port");
        command.add(Integer.toString(port));
        if (noOpen) command.add("--no-open");
        if (openCmd != null && !openCmd.isBlank()) {
            command.add("--open-cmd");
            command.add(openCmd);
        }
        if (noAutoCompile) command.add("--no-auto-compile");
        appendSourceRoots(command, project);
        if (allowExternalSourceRoots) command.add("--allow-external-source-roots");

        ProcessBuilder processBuilder = new ProcessBuilder(command)
                .directory(project.getBasedir())
                .inheritIO();
        Process process = null;
        try {
            process = processBuilder.start();
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new MojoExecutionException("Playwright UI exited with code " + exitCode);
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot start Playwright UI", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            throw new MojoExecutionException("Playwright UI was interrupted", e);
        }
    }

    static void appendSourceRoots(List<String> command, MavenProject project) {
        for (String root : project.getTestCompileSourceRoots()) {
            command.add("--test-source-root");
            command.add(root);
        }
        for (String root : project.getCompileSourceRoots()) {
            command.add("--main-source-root");
            command.add(root);
        }
    }

    private String buildClasspath() throws MojoExecutionException {
        Set<String> elements;
        try {
            elements = new LinkedHashSet<>(project.getTestClasspathElements());
        } catch (Exception e) {
            throw new MojoExecutionException("Cannot resolve the project test classpath", e);
        }
        Artifact library = pluginArtifacts.stream()
                .filter(artifact -> "io.github.pavellavrinovich".equals(artifact.getGroupId())
                        && "playwright-ui-lib".equals(artifact.getArtifactId()))
                .findFirst()
                .orElseThrow(() -> new MojoExecutionException("playwright-ui-lib is missing from the plugin classpath"));
        if (library.getFile() == null) {
            throw new MojoExecutionException("playwright-ui-lib has not been resolved");
        }
        elements.add(library.getFile().getAbsolutePath());
        return String.join(File.pathSeparator, elements);
    }

    private static String javaBin() {
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        return Paths.get(System.getProperty("java.home"), "bin", executable).toString();
    }
}
