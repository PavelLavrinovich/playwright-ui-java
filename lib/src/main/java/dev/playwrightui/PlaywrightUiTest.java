package dev.playwrightui;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Base class for Playwright tests that should appear in playwright-ui-java
 * with per-test traces. Provides a fresh {@link #context} and {@link #page}
 * per test.
 */
@ExtendWith(PlaywrightUiExtension.class)
public abstract class PlaywrightUiTest {
    protected BrowserContext context;
    protected Page page;
}
