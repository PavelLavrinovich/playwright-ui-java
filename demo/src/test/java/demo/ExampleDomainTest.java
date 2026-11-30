package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ExampleDomainTest extends PlaywrightUiTest {

    @Test
    @Tag("smoke")
    @DisplayName("example.com открывается с правильным заголовком")
    void exampleDomain() {
        page.navigate("https://example.com");
        assertTrue(page.title().contains("Example Domain"));
    }
}
