package dev.playwrightui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Extracts the bundled Trace Viewer / UI Mode frontend from the playwright
 * driver jar found on the classpath. Cached per driver version.
 *
 * The assets are internal to Playwright — version coupling is intentional:
 * we always extract from the exact driver version the project uses.
 */
public final class ViewerAssets {

    private static final String ASSETS_PREFIX = "driver/package/lib/vite/traceViewer/";

    private ViewerAssets() {}

    /**
     * @return directory with the extracted traceViewer assets (index.html, uiMode.html, ...)
     */
    public static Path extract(Path workDir) {
        Path driverJar = findDriverJar();
        String version = driverVersion(driverJar);
        Path target = workDir.resolve("viewer-" + version);
        if (Files.isRegularFile(target.resolve("uiMode.html")))
            return target; // cached

        try {
            Files.createDirectories(target);
            try (JarFile jar = new JarFile(driverJar.toFile())) {
                var entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry e = entries.nextElement();
                    if (e.isDirectory() || !e.getName().startsWith(ASSETS_PREFIX))
                        continue;
                    Path out = target.resolve(e.getName().substring(ASSETS_PREFIX.length()));
                    Files.createDirectories(out.getParent());
                    try (InputStream in = jar.getInputStream(e)) {
                        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to extract trace viewer assets from " + driverJar, e);
        }
        return target;
    }

    private static Path findDriverJar() {
        for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
            Path p = Path.of(entry);
            String name = p.getFileName().toString();
            if (name.matches("driver-.*\\.jar")) {
                // playwright driver jar: com.microsoft.playwright:driver
                try (JarFile jar = new JarFile(p.toFile())) {
                    if (jar.getEntry(ASSETS_PREFIX + "index.html") != null)
                        return p;
                } catch (IOException ignored) {}
            }
        }
        throw new IllegalStateException(
                "Playwright driver jar not found on classpath. " +
                "Add com.microsoft.playwright:playwright to the project and run from its test classpath.");
    }

    private static String driverVersion(Path jar) {
        String name = jar.getFileName().toString();
        return name.replaceAll("^driver-", "").replaceAll("\\.jar$", "");
    }
}
