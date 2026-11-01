package dev.playwrightui;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tokenizer tests for the --open-cmd template (TASK3): quotes, spaces in the
 * substituted path, placeholder replacement after tokenization.
 */
class BuildCommandTest {

    @Test
    void simpleTemplateSplitsOnSpaces() {
        List<String> cmd = UiServer.buildCommand(
                "code -g {file}:{line}", "C:/proj/A.java", 12, 1);
        assertEquals(List.of("code", "-g", "C:/proj/A.java:12"), cmd);
    }

    @Test
    void quotedExecutableWithSpacesStaysOneToken() {
        List<String> cmd = UiServer.buildCommand(
                "\"C:\\Program Files\\JetBrains\\idea64.exe\" {file}:{line}:{column}",
                "C:/proj/A.java", 7, 3);
        assertEquals(List.of(
                "C:\\Program Files\\JetBrains\\idea64.exe",
                "C:/proj/A.java:7:3"), cmd);
    }

    @Test
    void pathWithSpacesIsOneArgumentBecauseSubstitutionFollowsTokenization() {
        List<String> cmd = UiServer.buildCommand(
                "editor --file {file} --go {line}",
                "C:/My Projects/demo src/Test.java", 42, 1);
        assertEquals(List.of(
                "editor", "--file", "C:/My Projects/demo src/Test.java", "--go", "42"), cmd);
    }

    @Test
    void columnPlaceholderSubstituted() {
        List<String> cmd = UiServer.buildCommand(
                "idea64.exe {file}:{line}:{column}", "F.java", 5, 9);
        assertEquals(List.of("idea64.exe", "F.java:5:9"), cmd);
    }
}
