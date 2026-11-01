package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.Test;

class BrowserNameTest extends PlaywrightUiTest {

    @Test
    void browserName() {
        System.out.println("BROWSER_TYPE " + context.browser().browserType().name());
    }
}
