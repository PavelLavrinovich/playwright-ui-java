package dev.playwrightui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Tracing;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * JUnit 5 extension that records a Playwright trace per test into
 * {@code .playwright-ui/traces/<base64(uniqueId)>.zip}, so the UI Mode server
 * can attach it to the test result. Active only in playwright-ui-java runs —
 * in plain `mvn test` it stays inert unless PWUI_TRACE=on is set.
 *
 * <p>PWUI_TRACE is the master switch; PWUI_TRACE_MODE picks the policy:
 * {@code on} (always save), {@code retain-on-failure} (default — save only
 * when the test failed), {@code off} (context and page are still provided,
 * tracing is never started). "Failed" = {@link ExtensionContext#getExecutionException()}
 * non-empty in afterEach. Measured on JUnit 5.12: it is non-empty for aborted
 * tests too (failed assumption → TestAbortedException), so aborted tests keep
 * their trace — they are not special-cased.
 *
 * <p>Headed mode: env PWUI_HEADED=1. Browser: env PWUI_BROWSER —
 * {@code chromium} (default) | {@code firefox} | {@code webkit},
 * case-insensitive; see {@link #browserType(Playwright)}.
 */
public class PlaywrightUiExtension implements BeforeAllCallback, BeforeEachCallback,
        AfterEachCallback, AfterAllCallback {

    private static final ExtensionContext.Namespace NS =
            ExtensionContext.Namespace.create(PlaywrightUiExtension.class);

    /** Trace write policy, see {@link #traceMode()}. */
    enum TraceMode { ON, RETAIN_ON_FAILURE, OFF }

    static boolean tracingEnabled() {
        String v = System.getenv("PWUI_TRACE");
        return v != null && (v.equals("on") || v.equals("1") || v.equals("true"));
    }

    /** PWUI_TRACE_MODE; unrecognized or unset → retain-on-failure (the default). */
    static TraceMode traceMode() {
        String v = System.getenv("PWUI_TRACE_MODE");
        if (v == null) return TraceMode.RETAIN_ON_FAILURE;
        return switch (v) {
            case "on" -> TraceMode.ON;
            case "off" -> TraceMode.OFF;
            default -> TraceMode.RETAIN_ON_FAILURE;
        };
    }

    /**
     * PWUI_BROWSER: {@code chromium} | {@code firefox} | {@code webkit},
     * case-insensitive; unset → chromium. Unknown value → warning on stderr
     * and fallback to chromium.
     */
    static BrowserType browserType(Playwright playwright) {
        String raw = System.getenv("PWUI_BROWSER");
        String name = raw == null ? "chromium" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (name) {
            case "firefox" -> playwright.firefox();
            case "webkit" -> playwright.webkit();
            case "chromium" -> playwright.chromium();
            default -> {
                if (raw != null)
                    System.err.println("pwui: unknown PWUI_BROWSER \"" + raw
                            + "\", falling back to chromium");
                yield playwright.chromium();
            }
        };
    }

    /** Browsers still open; closed by {@link #closeOpenBrowsers()} on JVM shutdown. */
    private static final java.util.Set<BrowserHolder> OPEN =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Holds playwright+browser for the whole test class; closed by the store. */
    private static final class BrowserHolder implements ExtensionContext.Store.CloseableResource {
        final Browser browser;
        private final Playwright playwright;

        BrowserHolder() {
            playwright = Playwright.create();
            try {
                browser = browserType(playwright).launch(new BrowserType.LaunchOptions()
                        .setHeadless(!"1".equals(System.getenv("PWUI_HEADED"))));
            } catch (RuntimeException | Error e) {
                playwright.close();
                throw e;
            }
            OPEN.add(this);
        }

        @Override public void close() {
            if (!OPEN.remove(this)) return; // already closed by the shutdown hook
            browser.close();
            playwright.close();
        }
    }

    /**
     * Closes every browser still open. Called from RunnerMain's shutdown hook:
     * a stop kills the child JVM mid-class, so the JUnit store never runs its
     * CloseableResource cleanup and the browser would outlive the runner.
     */
    static void closeOpenBrowsers() {
        for (BrowserHolder holder : OPEN)
            try {
                holder.close();
            } catch (Throwable ignored) {
                // the JVM is going down — best effort only
            }
    }

    @Override
    public void beforeAll(ExtensionContext context) {
        if (!tracingEnabled()) return;
        try {
            context.getStore(NS).put("holder", new BrowserHolder());
        } catch (RuntimeException e) {
            context.getStore(NS).put("launchError", e);
        }
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (!tracingEnabled()) return;
        RuntimeException launchError = (RuntimeException) context.getStore(NS).get("launchError");
        if (launchError != null) throw launchError;
        BrowserHolder holder = (BrowserHolder) context.getStore(NS).get("holder");
        if (holder == null) return;
        BrowserContext browserContext = holder.browser.newContext();
        if (traceMode() != TraceMode.OFF) {
            browserContext.tracing().start(new Tracing.StartOptions()
                    .setScreenshots(true).setSnapshots(true).setSources(true));
        }
        Page page = browserContext.newPage();

        context.getStore(NS).put("context", browserContext);
        context.getStore(NS).put("page", page);
        if (context.getTestInstance().orElse(null) instanceof PlaywrightUiTest t) {
            t.context = browserContext;
            t.page = page;
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        if (!tracingEnabled()) return;
        BrowserContext browserContext = (BrowserContext) context.getStore(NS).remove("context");
        if (browserContext == null) return;
        try {
            TraceMode mode = traceMode();
            if (mode == TraceMode.OFF) {
                // tracing was never started; the browser context still must close
            } else if (mode == TraceMode.ON || context.getExecutionException().isPresent()) {
                Path trace = TraceStore.tracePath(context.getUniqueId());
                Files.createDirectories(trace.getParent());
                browserContext.tracing().stop(new Tracing.StopOptions().setPath(trace));
            } else {
                // passed under retain-on-failure — stop and discard, leave no zip
                browserContext.tracing().stop();
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write trace for " + context.getUniqueId(), e);
        } finally {
            browserContext.close();
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        // resources closed via CloseableResource in the store
    }
}
