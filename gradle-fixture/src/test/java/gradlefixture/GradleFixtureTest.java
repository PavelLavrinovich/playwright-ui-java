package gradlefixture;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GradleFixtureTest extends PlaywrightUiTest {
    @Test
    void opensExampleDomain() {
        page.navigate("https://example.com");
        assertEquals("Example Domain", page.title());
    }
}
