package dev.playwrightui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Tracing;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.engine.UniqueId;
import org.opentest4j.TestAbortedException;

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
 * their trace — they are not special-cased. Dynamic tests do not run Jupiter's
 * per-test extension callbacks, so RunnerMain surrounds them with the same
 * tracing policy using the class browser.
 *
 * <p>Managed browser resources are created only for {@link PlaywrightUiTest}.
 * Plain {@code @ExtendWith} tests can register one existing BrowserContext via
 * {@link PlaywrightUiTracing}; its tracing stops after test execution and before
 * the fixture's {@code @AfterEach} closes the user resources.
 *
 * <p>Headed mode: env PWUI_HEADED=1. Browser: env PWUI_BROWSER —
 * {@code chromium} (default) | {@code firefox} | {@code webkit},
 * case-insensitive; see {@link #browserType(Playwright)}.
 */
public class PlaywrightUiExtension implements BeforeEachCallback, AfterTestExecutionCallback,
        AfterEachCallback, AfterAllCallback {

    private static final ExtensionContext.Namespace NS =
            ExtensionContext.Namespace.create(PlaywrightUiExtension.class);
    private static final String USER_TRACE = "userTrace";
    private static final ThreadLocal<ExtensionContext> CURRENT_TEST = new ThreadLocal<>();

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
    private static final java.util.Map<String, BrowserHolder> CLASS_HOLDERS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, BrowserContext> DYNAMIC_CONTEXTS =
            new java.util.concurrent.ConcurrentHashMap<>();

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

    private static final class UserTrace {
        final BrowserContext context;
        final boolean tracingStarted;
        java.util.List<TestArtifacts.RecordedVideo> videos;
        boolean finished;
        boolean discardIfPassed;

        UserTrace(BrowserContext context, boolean tracingStarted) {
            this.context = context;
            this.tracingStarted = tracingStarted;
        }
    }

    /**
     * Closes every browser still open. Called from RunnerMain's shutdown hook:
     * a stop kills the child JVM mid-class, so the JUnit store never runs its
     * CloseableResource cleanup and the browser would outlive the runner.
     */
    static void closeOpenBrowsers() {
        for (BrowserContext context : DYNAMIC_CONTEXTS.values())
            try {
                context.close();
            } catch (Throwable ignored) {
            }
        DYNAMIC_CONTEXTS.clear();
        for (BrowserHolder holder : OPEN)
            try {
                holder.close();
            } catch (Throwable ignored) {
                // the JVM is going down — best effort only
            }
    }

    static void beforeDynamicTest(String uniqueId) {
        if (!tracingEnabled()) return;
        BrowserHolder holder = CLASS_HOLDERS.get(testClassName(uniqueId));
        if (holder == null) return;
        Browser.NewContextOptions options = TestArtifacts.newContextOptions(uniqueId);
        BrowserContext context = options == null
                ? holder.browser.newContext() : holder.browser.newContext(options);
        if (traceMode() != TraceMode.OFF)
            context.tracing().start(new Tracing.StartOptions()
                    .setScreenshots(true).setSnapshots(true).setSources(true));
        context.newPage();
        DYNAMIC_CONTEXTS.put(uniqueId, context);
    }

    static void afterDynamicTest(String uniqueId, boolean retainTrace, boolean failed) {
        BrowserContext context = DYNAMIC_CONTEXTS.remove(uniqueId);
        if (context == null) return;
        java.util.List<TestArtifacts.RecordedVideo> videos = TestArtifacts.beforeClose(uniqueId, failed, context);
        try {
            TraceMode mode = traceMode();
            if (mode == TraceMode.ON || (mode == TraceMode.RETAIN_ON_FAILURE && retainTrace)) {
                Path trace = TraceStore.tracePath(uniqueId);
                Files.createDirectories(trace.getParent());
                context.tracing().stop(new Tracing.StopOptions().setPath(trace));
            } else if (mode != TraceMode.OFF) {
                context.tracing().stop();
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write trace for " + uniqueId, e);
        } finally {
            context.close();
            TestArtifacts.afterClose(uniqueId, videos, TestArtifacts.retainVideo(failed), true);
        }
    }

    private static String testClassName(String uniqueId) {
        return UniqueId.parse(uniqueId).getSegments().stream()
                .filter(segment -> "class".equals(segment.getType())
                        || "nested-class".equals(segment.getType()))
                .map(UniqueId.Segment::getValue).reduce((outer, nested) -> nested).orElse("");
    }

    static void registerUserContext(BrowserContext browserContext) {
        if (!tracingEnabled()) return;
        ExtensionContext test = CURRENT_TEST.get();
        if (test == null) {
            throw new IllegalStateException("pwui: no active JUnit test; register the context "
                    + "from @BeforeEach or the test body");
        }
        java.util.Objects.requireNonNull(browserContext, "context");
        ExtensionContext.Store store = test.getStore(NS);
        if (store.get("context") != null) {
            throw new IllegalStateException("pwui: this test already has a library-managed context; "
                    + "use @ExtendWith without PlaywrightUiTest for a user-managed context");
        }
        if (store.get(USER_TRACE) != null) {
            if (traceMode() == TraceMode.OFF) return;
            throw new IllegalStateException("pwui: a BrowserContext is already registered for "
                    + test.getUniqueId() + "; only one user context per test is supported");
        }
        if (traceMode() == TraceMode.OFF) {
            store.put(USER_TRACE, new UserTrace(browserContext, false));
            return;
        }
        try {
            browserContext.tracing().start(new Tracing.StartOptions()
                    .setScreenshots(true).setSnapshots(true).setSources(true));
        } catch (RuntimeException e) {
            String detail = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (detail.contains("trac") && detail.contains("already")) {
                throw new IllegalStateException("pwui: tracing is already started for this "
                        + "BrowserContext; the existing session was left untouched. Stop it before "
                        + "registration or do not register this context", e);
            }
            throw new IllegalStateException("pwui: cannot start tracing the user BrowserContext; "
                    + "the context was left untouched", e);
        }
        store.put(USER_TRACE, new UserTrace(browserContext, true));
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (!tracingEnabled()) return;
        CURRENT_TEST.set(context);
        if (!(context.getTestInstance().orElse(null) instanceof PlaywrightUiTest testInstance)) return;

        ExtensionContext.Store classStore = classStore(context);
        RuntimeException launchError = (RuntimeException) classStore.get("launchError");
        if (launchError != null) throw launchError;
        BrowserHolder holder = (BrowserHolder) classStore.get("holder");
        if (holder == null) {
            try {
                holder = new BrowserHolder();
                classStore.put("holder", holder);
                CLASS_HOLDERS.put(context.getRequiredTestClass().getName(), holder);
            } catch (RuntimeException e) {
                classStore.put("launchError", e);
                throw e;
            }
        }
        Browser.NewContextOptions options = TestArtifacts.newContextOptions(context.getUniqueId());
        BrowserContext browserContext = options == null
                ? holder.browser.newContext() : holder.browser.newContext(options);
        if (traceMode() != TraceMode.OFF) {
            browserContext.tracing().start(new Tracing.StartOptions()
                    .setScreenshots(true).setSnapshots(true).setSources(true));
        }
        Page page = browserContext.newPage();

        context.getStore(NS).put("context", browserContext);
        context.getStore(NS).put("page", page);
        testInstance.context = browserContext;
        testInstance.page = page;
    }

    private static ExtensionContext.Store classStore(ExtensionContext context) {
        ExtensionContext current = context;
        while (current.getTestMethod().isPresent()) {
            current = current.getParent().orElseThrow(() ->
                    new IllegalStateException("pwui: no class context for " + context.getUniqueId()));
        }
        return current.getStore(NS);
    }

    @Override
    public void afterTestExecution(ExtensionContext context) {
        if (!tracingEnabled()) return;
        BrowserContext managed = (BrowserContext) context.getStore(NS).get("context");
        if (managed != null) {
            context.getStore(NS).put("videos", TestArtifacts.beforeClose(
                    context.getUniqueId(), isFailure(context), managed));
        }
        UserTrace userTrace = (UserTrace) context.getStore(NS).get(USER_TRACE);
        if (userTrace != null) {
            userTrace.videos = TestArtifacts.beforeClose(
                    context.getUniqueId(), isFailure(context), userTrace.context);
            if (userTrace.tracingStarted) finishUserTrace(context, userTrace);
        }
    }

    private static boolean isFailure(ExtensionContext context) {
        Throwable throwable = context.getExecutionException().orElse(null);
        return throwable != null && !(throwable instanceof TestAbortedException);
    }

    private static void finishUserTrace(ExtensionContext context, UserTrace userTrace) {
        if (userTrace.finished) return;
        if (!userTrace.tracingStarted) {
            userTrace.finished = true;
            return;
        }
        TraceMode mode = traceMode();
        if (mode == TraceMode.OFF) {
            userTrace.finished = true;
            return;
        }
        Path trace = TraceStore.tracePath(context.getUniqueId());
        try {
            Files.createDirectories(trace.getParent());
            userTrace.context.tracing().stop(new Tracing.StopOptions().setPath(trace));
            userTrace.finished = true;
            userTrace.discardIfPassed = mode == TraceMode.RETAIN_ON_FAILURE
                    && context.getExecutionException().isEmpty();
        } catch (IOException e) {
            throw new RuntimeException("Failed to write trace for " + context.getUniqueId(), e);
        } catch (RuntimeException e) {
            userTrace.finished = true;
            throw new RuntimeException("pwui: failed to finish trace for " + context.getUniqueId()
                    + "; keep the user BrowserContext open until fixture teardown", e);
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        if (!tracingEnabled()) return;
        try {
            UserTrace userTrace = (UserTrace) context.getStore(NS).remove(USER_TRACE);
            if (userTrace != null) {
                if (userTrace.videos == null)
                    userTrace.videos = TestArtifacts.beforeClose(
                            context.getUniqueId(), isFailure(context), userTrace.context);
                if (userTrace.tracingStarted) finishUserTrace(context, userTrace);
                if (userTrace.discardIfPassed && context.getExecutionException().isEmpty()) {
                    TraceStore.deleteTrace(TraceStore.tracesDir(), context.getUniqueId());
                }
                TestArtifacts.afterClose(context.getUniqueId(), userTrace.videos,
                        TestArtifacts.retainVideo(isFailure(context)), false);
            }

            BrowserContext browserContext = (BrowserContext) context.getStore(NS).remove("context");
            if (browserContext == null) return;
            @SuppressWarnings("unchecked")
            java.util.List<TestArtifacts.RecordedVideo> captured = (java.util.List<TestArtifacts.RecordedVideo>) context.getStore(NS).remove("videos");
            java.util.List<TestArtifacts.RecordedVideo> videos = captured != null ? captured
                    : TestArtifacts.beforeClose(context.getUniqueId(), isFailure(context), browserContext);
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
                TestArtifacts.afterClose(context.getUniqueId(), videos,
                        TestArtifacts.retainVideo(isFailure(context)), true);
            }
        } finally {
            CURRENT_TEST.remove();
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        CLASS_HOLDERS.remove(context.getRequiredTestClass().getName());
    }
}
