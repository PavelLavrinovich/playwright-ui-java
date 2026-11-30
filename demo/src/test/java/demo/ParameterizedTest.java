package demo;

import dev.playwrightui.PlaywrightUiTest;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Tag;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

@Tag("parameterized")
class ParameterizedTest extends PlaywrightUiTest {

    @Tag("smoke")
    @org.junit.jupiter.params.ParameterizedTest(name = "сумма {0}")
    @org.junit.jupiter.params.provider.CsvSource({"1,2", "2,4", "3,4"})
    void sumTest(int a, int expected) {
        assertEquals(expected, a + a, "сумма " + a);
    }

    @Tag("repeated")
    @org.junit.jupiter.api.RepeatedTest(2)
    void repeatMixed(RepetitionInfo repetition) {
        assertEquals(1, repetition.getCurrentRepetition(), "второе повторение падает");
    }

    @Tag("dynamic")
    @org.junit.jupiter.api.TestFactory
    Stream<DynamicNode> dynamicOk() {
        return Stream.of(
                dynamicTest("dyn-a", () -> assertEquals(1, 1)),
                dynamicTest("dyn-b", () -> assertEquals(2, 3, "динамический провал")),
                dynamicTest("dyn-skipped", () -> org.junit.jupiter.api.Assumptions.assumeTrue(false)),
                dynamicTest("duplicate", () -> assertTrue(true)),
                dynamicTest("duplicate", () -> assertTrue(true)),
                dynamicContainer("group", List.of(
                        dynamicTest("nested-ok", () -> assertTrue(true)),
                        dynamicContainer("inner", List.of(
                                dynamicTest("nested-failed",
                                        () -> assertEquals("expected", "actual")))))));
    }
}
