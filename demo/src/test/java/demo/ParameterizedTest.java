package demo;

import dev.playwrightui.PlaywrightUiTest;

import java.util.stream.Stream;

/**
 * TASK4: параметризованный тест — один узел в дереве, три invocations,
 * последний набор падает (проверка агрегации failed).
 * Класс называется ParameterizedTest, поэтому аннотации — по FQN.
 * @RepeatedTest / @TestFactory — как минимум не должны ломать discovery.
 */
class ParameterizedTest extends PlaywrightUiTest {

    @org.junit.jupiter.params.ParameterizedTest(name = "сумма {0}")
    @org.junit.jupiter.params.provider.CsvSource({"1,2", "2,4", "3,4"})
    void sumTest(int a, int expected) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, a + a, "сумма " + a);
    }

    @org.junit.jupiter.api.RepeatedTest(2)
    void repeatOk() {
        org.junit.jupiter.api.Assertions.assertTrue(true);
    }

    @org.junit.jupiter.api.TestFactory
    Stream<org.junit.jupiter.api.DynamicTest> dynamicOk() {
        return Stream.of(
                org.junit.jupiter.api.DynamicTest.dynamicTest("dyn-a", () -> {
                    org.junit.jupiter.api.Assertions.assertEquals(1, 1);
                }),
                org.junit.jupiter.api.DynamicTest.dynamicTest("dyn-b", () -> {
                    org.junit.jupiter.api.Assertions.assertEquals(2, 2);
                }));
    }
}
