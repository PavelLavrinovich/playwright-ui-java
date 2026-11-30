package extrafixture;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class AdditionalRootTest extends PlaywrightUiTest {
    @Test
    void runsFromAdditionalRoot() {
        page.navigate("https://example.com");
        assertEquals("Example Domain", page.title());
    }
}
