package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BrokenExpectationTest extends PlaywrightUiTest {

    @Test
    @DisplayName("падающий тест: неверное ожидание заголовка")
    void wrongTitle() {
        page.navigate("https://example.com");
        assertEquals("Totally Wrong Title", page.title());
    }
}
