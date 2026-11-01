package demo;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaywrightDocsTest extends PlaywrightUiTest {

    @Test
    @DisplayName("playwright.dev: переход по Get started")
    void getStarted() {
        page.navigate("https://playwright.dev");
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Get started")).click();
        assertTrue(page.url().contains("intro"));
    }
}
