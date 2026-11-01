package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OverloadedTest extends PlaywrightUiTest {

    @Test
    void overloaded() {
        assertTrue(true);
    }

    @ParameterizedTest
    @ValueSource(strings = "value")
    void overloaded(String value) {
        assertEquals("value", value);
    }
}
