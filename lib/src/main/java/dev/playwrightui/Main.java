package dev.playwrightui;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Entry point:
 * <pre>{@code
 * java -cp <project test classpath> dev.playwrightui.Main --package <tests.package>
 *      [--port N] [--no-open] [--open-cmd <template>] [--no-auto-compile]
 *      [--test-source-root <path>]... [--main-source-root <path>]...
 *      [--allow-external-source-roots]
 * }</pre>
 *
 * Run it from the project root. Requires the project test classpath (so the
 * child JVM can discover/run tests) including com.microsoft.playwright:playwright
 * (the driver jar provides the UI frontend assets).
 *
 * Auto-compile: before listTests/runTests the server runs
 * {@code mvn [-o] test-compile} in the project root (see TASK5).
 * {@code --no-auto-compile} disables that step.
 */
public class Main {
    public static void main(String[] args) throws Exception {
        String testsPackage = null;
        int port = 0;
        boolean open = true;
        String openCmd = "";
        boolean autoCompile = true;
        Path projectRoot = Paths.get("").toAbsolutePath().normalize();
        SourceRoots.Builder sourceRoots = new SourceRoots.Builder(projectRoot);
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--package" -> testsPackage = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--open-cmd" -> openCmd = args[++i];
                case "--no-open" -> open = false;
                case "--no-auto-compile" -> autoCompile = false;
                case "--test-source-root" -> sourceRoots.addTest(args[++i]);
                case "--main-source-root" -> sourceRoots.addMain(args[++i]);
                case "--allow-external-source-roots" -> sourceRoots.allowExternal();
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (testsPackage == null)
            throw new IllegalArgumentException("Missing required --package <tests.package>");

        Path workDir = projectRoot.resolve(".playwright-ui");
        Path viewerDir = ViewerAssets.extract(workDir);

        UiServer server = new UiServer(projectRoot, viewerDir, testsPackage, openCmd, autoCompile,
                sourceRoots.build());
        int actualPort = server.start(port);
        String url = "http://127.0.0.1:" + actualPort + "/";
        System.out.println("Playwright UI for Java");
        System.out.println("URL " + url);
        if (open && Desktop.isDesktopSupported())
            Desktop.getDesktop().browse(URI.create(url));
        System.out.println("READY");
        Thread.currentThread().join();
    }
}
