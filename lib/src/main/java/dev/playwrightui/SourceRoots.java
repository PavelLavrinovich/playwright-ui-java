package dev.playwrightui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

final class SourceRoots {
    static final String DEFAULT_TEST_ROOT = "src/test/java";
    static final String DEFAULT_MAIN_ROOT = "src/main/java";

    private final Path projectRoot;
    private final List<Path> testRoots;
    private final List<Path> mainRoots;

    private SourceRoots(Path projectRoot, List<Path> testRoots, List<Path> mainRoots) {
        this.projectRoot = projectRoot;
        this.testRoots = List.copyOf(testRoots);
        this.mainRoots = List.copyOf(mainRoots);
    }

    static SourceRoots defaults(Path projectRoot) {
        return new Builder(projectRoot).build();
    }

    List<Path> testRoots() {
        return testRoots;
    }

    List<Path> allRoots() {
        LinkedHashSet<Path> roots = new LinkedHashSet<>(testRoots);
        roots.addAll(mainRoots);
        return List.copyOf(roots);
    }

    String testDir() {
        return location(testRoots.get(0));
    }

    String testSource(String relativePath) {
        Path relative = Path.of(relativePath);
        for (Path root : testRoots) {
            Path candidate = root.resolve(relative).normalize();
            if (Files.isRegularFile(candidate)) return location(candidate);
        }
        return location(testRoots.get(0).resolve(relative).normalize());
    }

    String location(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        return absolute.startsWith(projectRoot)
                ? projectRoot.relativize(absolute).toString()
                : absolute.toString();
    }

    boolean canRead(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        if (absolute.startsWith(projectRoot)) return true;
        for (Path root : allRoots())
            if (absolute.startsWith(root)) return true;
        return false;
    }

    List<String> runnerArgs() {
        List<String> args = new ArrayList<>();
        for (Path root : testRoots) {
            args.add("--test-source-root");
            args.add(root.toString());
        }
        for (Path root : mainRoots) {
            args.add("--main-source-root");
            args.add(root.toString());
        }
        if (allRoots().stream().anyMatch(root -> !root.startsWith(projectRoot)))
            args.add("--allow-external-source-roots");
        return args;
    }

    static final class Builder {
        private final Path projectRoot;
        private final LinkedHashSet<String> testRoots = new LinkedHashSet<>();
        private final LinkedHashSet<String> mainRoots = new LinkedHashSet<>();
        private boolean allowExternal;

        Builder(Path projectRoot) {
            this.projectRoot = projectRoot.toAbsolutePath().normalize();
        }

        Builder addTest(String path) {
            testRoots.add(path);
            return this;
        }

        Builder addMain(String path) {
            mainRoots.add(path);
            return this;
        }

        Builder allowExternal() {
            allowExternal = true;
            return this;
        }

        SourceRoots build() {
            if (testRoots.isEmpty()) testRoots.add(DEFAULT_TEST_ROOT);
            if (mainRoots.isEmpty()) mainRoots.add(DEFAULT_MAIN_ROOT);
            List<Path> resolvedTests = testRoots.stream().map(this::resolve).toList();
            List<Path> resolvedMain = mainRoots.stream().map(this::resolve).toList();
            return new SourceRoots(projectRoot, resolvedTests, resolvedMain);
        }

        private Path resolve(String value) {
            Path path = Path.of(value);
            Path resolved = (path.isAbsolute() ? path : projectRoot.resolve(path))
                    .toAbsolutePath().normalize();
            if (!allowExternal && !resolved.startsWith(projectRoot))
                throw new IllegalArgumentException("Source root is outside the project; "
                        + "use --allow-external-source-roots explicitly: " + value);
            return resolved;
        }
    }
}
