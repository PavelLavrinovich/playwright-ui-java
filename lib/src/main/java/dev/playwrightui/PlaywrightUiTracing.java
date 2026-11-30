package dev.playwrightui;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

import java.lang.reflect.InvocationTargetException;

/** Registers an existing Playwright context for tracing by {@link PlaywrightUiExtension}. */
public final class PlaywrightUiTracing {

    private PlaywrightUiTracing() {}

    /**
     * Starts tracing the supplied context for the current JUnit test. Call from
     * {@code @BeforeEach} or the test body after creating the context and before
     * its first Playwright action. The fixture retains ownership of the context.
     *
     * <p>One user context can be registered per test. With {@code PWUI_TRACE_MODE=off}
     * or without {@code PWUI_TRACE=on}, this method does nothing.
     *
     * @throws IllegalStateException if tracing is already active, another context
     *                               is registered, or there is no current test
     */
    public static void register(BrowserContext context) {
        PlaywrightUiExtension.registerUserContext(context);
    }

    /**
     * Opens Playwright Inspector's locator picker and waits for the user to pick
     * an element. Available in headed UI runs with Playwright 1.64 or newer.
     * Stop in UI Mode terminates the waiting run and its browser processes.
     */
    public static Locator pickLocator(Page page) {
        java.util.Objects.requireNonNull(page, "page");
        if (!PlaywrightUiExtension.tracingEnabled())
            throw new IllegalStateException("pwui: Pick Locator is available only in a UI run");
        if (!"1".equals(System.getenv("PWUI_HEADED")))
            throw new IllegalStateException("pwui: Pick Locator requires PWUI_HEADED=1");
        try {
            return (Locator) page.getClass().getMethod("pickLocator").invoke(page);
        } catch (NoSuchMethodException e) {
            throw new UnsupportedOperationException(
                    "pwui: Pick Locator requires Playwright 1.64 or newer", e);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("pwui: cannot open Playwright Inspector", e);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("pwui: Playwright Inspector failed", cause);
        }
    }
}
