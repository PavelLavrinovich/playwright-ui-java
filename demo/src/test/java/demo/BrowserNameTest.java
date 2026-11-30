package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("smoke")
class BrowserNameTest extends PlaywrightUiTest {

    @Test
    void browserName() {
        System.out.println("BROWSER_TYPE " + context.browser().browserType().name());
    }
}
