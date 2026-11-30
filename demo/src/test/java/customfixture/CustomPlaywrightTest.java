package customfixture;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Tracing;
import com.sun.net.httpserver.HttpServer;
import dev.playwrightui.PlaywrightUiExtension;
import dev.playwrightui.PlaywrightUiTracing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(PlaywrightUiExtension.class)
public class CustomPlaywrightTest {

    private Playwright playwright;
    private Browser browser;
    private BrowserContext context;
    private Page page;
    private Path userVideoDir;
    private int playwrightCreations;
    private int browserLaunches;
    private int contextCreations;

    @BeforeEach
    void setUp(TestInfo testInfo) throws IOException {
        playwright = Playwright.create();
        playwrightCreations++;
        browser = playwright.chromium().launch();
        browserLaunches++;
        Browser.NewContextOptions options = null;
        if (videoRequested()) {
            userVideoDir = Path.of("target/custom-videos")
                    .resolve(java.util.UUID.randomUUID().toString());
            Files.createDirectories(userVideoDir);
            options = new Browser.NewContextOptions().setRecordVideoDir(userVideoDir);
        }
        context = options == null ? browser.newContext() : browser.newContext(options);
        contextCreations++;
        if (!testInfo.getTestMethod().orElseThrow().getName().startsWith("alreadyStartedTracing")) {
            PlaywrightUiTracing.register(context);
        }
        page = context.newPage();
        assertSingleUserLifecycle();
    }

    @AfterEach
    void tearDown() {
        if (context != null) context.close();
        if (browser != null) browser.close();
        if (playwright != null) playwright.close();
    }

    @Test
    void pickLocatorRequiresHeadedMode() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> PlaywrightUiTracing.pickLocator(page));
        assertTrue(error.getMessage().contains("PWUI_HEADED=1"));
    }

    @Test
    void userActions() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> respond(exchange, """
                <button id=load onclick="fetch('/api').then(r => r.text())
                  .then(t => document.querySelector('#result').textContent = t)">Load</button>
                <div id=result></div>
                """));
        server.createContext("/api", exchange -> respond(exchange, "ready"));
        server.start();
        try {
            page.navigate("http://127.0.0.1:" + server.getAddress().getPort());
            page.click("#load");
            page.waitForFunction("document.querySelector('#result').textContent === 'ready'");
            assertEquals("ready", page.locator("#result").textContent());
            assertSingleUserLifecycle();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void duplicateRegistrationIsDiagnosed() {
        if (tracingActive()) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> PlaywrightUiTracing.register(context));
            assertTrue(error.getMessage().contains("already registered"), error.getMessage());
        } else {
            assertDoesNotThrow(() -> PlaywrightUiTracing.register(context));
        }
        page.setContent("<p>user-owned page</p>");
        assertEquals("user-owned page", page.locator("p").textContent());
        assertSingleUserLifecycle();
    }

    @Test
    void alreadyStartedTracingIsLeftAlone() throws IOException {
        context.tracing().start(new Tracing.StartOptions().setScreenshots(true).setSnapshots(true));
        if (tracingActive()) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> PlaywrightUiTracing.register(context));
            assertTrue(error.getMessage().contains("already started"), error.getMessage());
        } else {
            assertDoesNotThrow(() -> PlaywrightUiTracing.register(context));
        }
        page.setContent("<p>foreign tracing still works</p>");
        Path trace = Files.createTempFile("pwui-foreign-session", ".zip");
        try {
            context.tracing().stop(new Tracing.StopOptions().setPath(trace));
            assertTrue(Files.size(trace) > 0);
            assertSingleUserLifecycle();
        } finally {
            Files.deleteIfExists(trace);
        }
    }

    @Test
    void intentionalFailure() {
        page.setContent("<p>failure is traced</p>");
        assertEquals("expected", "actual");
    }

    private boolean videoRequested() {
        String mode = System.getenv("PWUI_VIDEO_MODE");
        return mode != null && !"off".equals(mode);
    }

    private boolean tracingActive() {
        String enabled = System.getenv("PWUI_TRACE");
        return enabled != null && !"off".equals(System.getenv("PWUI_TRACE_MODE"));
    }

    private void assertSingleUserLifecycle() {
        assertEquals(1, playwrightCreations);
        assertEquals(1, browserLaunches);
        assertEquals(1, contextCreations);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
