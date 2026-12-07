# playwright-ui-java

Playwright **UI Mode for Java** (JUnit 5): a local web interface with a test
explorer, selected test runs, live statuses, and time-travel debugging with
traces — without Node.js or `@playwright/test`.

The frontend is the stock `uiMode.html` / Trace Viewer extracted from the
Playwright driver version used by the project. The backend is Java: the
test-server protocol over WebSocket, with discovery and runs through the JUnit
Platform Launcher in a child JVM.

Version **0.2.0** is prepared for release.

![MVP screenshot](docs/images/mvp-proof.png)

## Installation and demo quick start

Requirements: JDK 17+, Maven 3.9+, and a Playwright browser. From the repository
root:

```bash
mvn clean install
cd demo
mvn playwright-ui:run -Dplaywright-ui.package=demo
```

`clean install` builds and installs the library and Maven plugin into the local
Maven repository. The `playwright-ui:run` command builds the demo test classpath
and starts the server. A browser opens with UI Mode: the test explorer is on the
left, F5 or the Run button starts a run, and clicking a test after the run opens
its trace with actions, DOM snapshots, and errors (the Errors tab). Stop the
server with `Ctrl+C`.

After the dependencies have been downloaded, the build also works offline with
`mvn -o clean install`. Verified with Maven 3.9.16, JDK 21 (Java 17 bytecode),
and Playwright 1.65.1.

## Using it in your project

Add the dependency and plugin declaration to `pom.xml`. Playwright and JUnit 5
must already be present among the project's test dependencies:

```xml
<dependency>
  <groupId>io.github.pavellavrinovich</groupId>
  <artifactId>playwright-ui-lib</artifactId>
  <version>0.2.0</version>
  <scope>test</scope>
</dependency>
```

```xml
<build>
  <plugins>
    <plugin>
      <groupId>io.github.pavellavrinovich</groupId>
      <artifactId>playwright-ui-maven-plugin</artifactId>
      <version>0.2.0</version>
    </plugin>
  </plugins>
</build>
```

Tests can extend `dev.playwrightui.PlaywrightUiTest`, which provides `page` and
`context` for each test, or use `@ExtendWith(PlaywrightUiExtension.class)`.
Start UI Mode from the project root:

```bash
mvn playwright-ui:run -Dplaywright-ui.package=com.example.tests
```

In PowerShell, quote `-D` arguments containing dots:

```powershell
mvn playwright-ui:run "-Dplaywright-ui.package=com.example.tests"
```

Without `-Dplaywright-ui.package`, all project tests are discovered and the
plugin prints a warning. Additional parameters:

| Parameter | Default | Purpose |
|---|---|---|
| `playwright-ui.package` | Empty (all tests) | Package used for discovery |
| `playwright-ui.port` | `0` | Server port; `0` selects a free port |
| `playwright-ui.noOpen` | `false` | Do not open a browser automatically |
| `playwright-ui.openCmd` | Empty | Open in IDE command template, for example `cmd /c code -g {file}:{line}` |
| `playwright-ui.noAutoCompile` | `false` | Disable `mvn test-compile` before list/run |
| `playwright-ui.allowExternalSourceRoots` | `false` | Allow source roots outside the project directory |

The Maven plugin passes the project's actual compile and test compile source
roots, including roots added by `build-helper-maven-plugin`. No additional
configuration is needed for generated or nonstandard test sources inside the
project. For low-level `Main`/`RunnerMain` launches, repeat
`--test-source-root <path>` and `--main-source-root <path>`; custom values
replace the corresponding `src/test/java` and `src/main/java` defaults. Paths
are normalized relative to the project root. External roots require the
explicit `--allow-external-source-roots` flag and are the only files outside
the project that the source/Open routes may access.

### Gradle

Requirements: JDK 17+, JUnit 5, and a Playwright browser. The separate
`io.github.pavellavrinovich.playwright-ui` plugin uses the selected source set's
runtime classpath; the runtime library itself has no Gradle dependency. A
published version resolves through the standard Gradle Plugin Portal without
additional `pluginManagement` repositories.

A typical `build.gradle` is:

```groovy
plugins {
    id "java"
    id "io.github.pavellavrinovich.playwright-ui" version "0.2.0"
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation "io.github.pavellavrinovich:playwright-ui-lib:0.2.0"
    testImplementation "com.microsoft.playwright:playwright:1.65.1"
    testImplementation "org.junit.jupiter:junit-jupiter:5.12.1"
    testRuntimeOnly "org.junit.platform:junit-platform-launcher:1.12.1"
}

test {
    useJUnitPlatform()
}

playwrightUi {
    testsPackage = "com.example.tests"
}
```

Start the UI from the project root:

```bash
./gradlew playwrightUi
```

On Windows, use `gradlew.bat playwrightUi`. The available settings are:

| Setting | Default | Purpose |
|---|---|---|
| `testsPackage` | Empty (all tests) | Package used for discovery |
| `port` | `0` | Server port; `0` selects a free port |
| `noOpen` | `false` | Do not open a browser automatically |
| `openCmd` | Empty | Open in IDE command template with `{file}`, `{line}`, and `{column}` |
| `noAutoCompile` | `false` | Do not depend on the selected source set's `classes` task |
| `sourceSet` | `test` | Source set whose Java roots and runtime classpath are used |
| `allowExternalSourceRoots` | `false` | Allow source roots outside the project directory |

By default, `playwrightUi` depends on the selected source set's `classes` task,
so Gradle compiles tests before the server starts. The UI process always uses
`--no-auto-compile` and never invokes Maven. After changing Java sources, stop
and restart the task to recompile; the watcher still reports source changes.
Test roots come from the selected source set's `java.srcDirs`, and main roots
come from the `main` source set. Paths with spaces are passed as individual JVM
arguments. External roots require `allowExternalSourceRoots = true`.

The repository contains a runnable fixture in `gradle-fixture/`. Its composite
build uses this `settings.gradle` to substitute the included plugin build:

```groovy
pluginManagement {
    includeBuild("playwright-ui-gradle-plugin")
}

rootProject.name = "playwright-ui-java"
include("gradle-fixture")
```

Verify the fixture with JDK 17+ and Maven on PATH (Maven is used only to install
the current library locally, not by the Gradle UI task):

```bash
mvn -o -DskipTests install
./gradlew :gradle-fixture:testClasses
java gradle-fixture/src/verify/java/GradleUiVerifier.java
```

The standalone verifier starts `:gradle-fixture:playwrightUi`, calls
`listTests`/`runTests` over WebSocket, executes a real browser action, downloads
the attached trace, checks its `trace.trace` entry, and stops the process tree.
Use `gradlew.bat` instead of `./gradlew` on Windows for the compile-only step;
the verifier selects the right wrapper automatically.

`PWUI_TRACE=on` is the master switch for the extension. Without it, the
extension does not initialize `browser`, `context`, or `page`. The UI server
sets it automatically for child JVMs. For a direct `mvn test`, set it in the
environment or in Surefire's `environmentVariables` configuration.

### Existing Playwright fixtures

Tests that already own their Playwright lifecycle do not need to extend
`PlaywrightUiTest`. Use `@ExtendWith(PlaywrightUiExtension.class)` and register
the existing context before its first action:

```java
@ExtendWith(PlaywrightUiExtension.class)
class ExistingPlaywrightTest {
    private Playwright playwright;
    private Browser browser;
    private BrowserContext context;
    private Page page;

    @BeforeEach
    void setUp() {
        playwright = Playwright.create();
        browser = playwright.chromium().launch();
        Browser.NewContextOptions options = new Browser.NewContextOptions();
        String videoMode = System.getenv("PWUI_VIDEO_MODE");
        if ("on".equals(videoMode) || "retain-on-failure".equals(videoMode))
            options.setRecordVideoDir(Path.of("target/custom-videos"));
        context = browser.newContext(options);
        PlaywrightUiTracing.register(context);
        page = context.newPage();
    }

    @AfterEach
    void tearDown() {
        context.close();
        browser.close();
        playwright.close();
    }

    @Test
    void example() {
        page.navigate("https://example.com");
    }
}
```

Plain `@ExtendWith` does not create a library browser, context, or page. The
fixture still owns and closes its resources; tracing stops after the test body,
before fixture teardown. One user context can be registered per test. A second
registration or an already-started tracing session is rejected with a diagnostic,
and the existing session is left untouched. Without `PWUI_TRACE=on`, or with
`PWUI_TRACE_MODE=off`, trace registration is a no-op. Do not register the context
provided by `PlaywrightUiTest`; it is already traced.

For video, a user-owned context must set `recordVideoDir` when it is created, as
in the example above. The extension copies the finalized WebM after the fixture
closes the context; the original file under `target/custom-videos` is retained.

### Parameterized, repeated, and dynamic tests

Before the first execution, `@ParameterizedTest`, `@RepeatedTest`, and
`@TestFactory` methods appear as placeholders because JUnit creates their
children only while executing. A run replaces those placeholders with a
separate node for every invocation and dynamic test, including nested dynamic
containers and equal display names. Each node keeps its stable full JUnit
uniqueId, display name, source location, status, errors, and trace attachment.
The stock UI presents equal titles as an expandable case with independent test
items, each with its own result and Run action.

A concrete invocation or dynamic test can be rerun on its own after the run;
neighboring invocations are not executed. The expanded tree is retained across
subsequent discovery requests. Editing test sources resets the expansion until
the next run, and stale traces from renamed invocations are purged.

### JUnit tags and filtering

JUnit `@Tag` metadata is shown in the stock UI with an `@` prefix. Tags declared
on a class apply to its methods, including parameterized and repeated
invocations; method tags are added without duplicates.

```java
@Tag("smoke")
class CheckoutTest {
    @Test
    @Tag("regression")
    void checkout() {}
}
```

Search for `@smoke` in the UI filter to show only matching tests, then use Run
to execute that filtered set. Tags do not change test names or JUnit uniqueIds.

### Trace policy: `PWUI_TRACE_MODE`

`PWUI_TRACE_MODE` controls trace recording. The server passes it from its own
environment to child JVMs:

| Value | Behavior |
|---|---|
| `retain-on-failure` (**default**) | Always calls `tracing.start`; saves a zip only for failed tests and calls `tracing.stop()` without a zip for passed tests |
| `on` | Saves a zip for every test |
| `off` | Does not call `tracing.start`; user-context registration is a no-op. `PlaywrightUiTest` still receives its browser/context/page. No zips are produced; runner report errors remain available in the UI Errors tab |

To see steps for successful UI runs as well, start the server with
`PWUI_TRACE_MODE=on`:

```powershell
$env:PWUI_TRACE_MODE = "on"
mvn playwright-ui:run "-Dplaywright-ui.package=com.example.tests"
```

An unknown value falls back to `retain-on-failure`. Every parameterized/repeated
invocation and every dynamic test has its own trace: the filename is the
base64url-encoded **full** uniqueId, including invocation/dynamic segments.
Neighboring invocations never overwrite each other's traces.

A missing zip does not break the UI: the frontend shows an empty trace model,
Source and Errors continue to work, and a request for a missing file
(`/trace/file?path=<zip>`) returns **404**.

Directory cleanup: after every `listTests`, the server removes files from
`.playwright-ui/traces/` whose base64url names decode to uniqueIds absent from
the latest expanded discovery, such as traces of renamed or deleted tests and
old aggregate template traces. Files with an unrecognized format are left
untouched. Before each run, traces for the selected tests are cleared so a
passed test cannot inherit a zip from a previous run.

### Video and failure screenshots

`PWUI_VIDEO_MODE` is independent of `PWUI_TRACE_MODE`:

| Value | Behavior |
|---|---|
| `off` (**default**) | No video is recorded |
| `on` | Saves one WebM per test in `.playwright-ui/videos/` |
| `retain-on-failure` | Records video but saves the WebM only for failed tests |

An unknown value falls back to `off`. The library creates recording options for
contexts it owns. For user-owned contexts, configure `recordVideoDir` as shown
in the fixture example; the library copies the first finalized video without
deleting the original. Video is finalized only after the context closes.

With `PWUI_TRACE=on`, every failed test also gets a full-page PNG in
`.playwright-ui/screenshots/`, including when `PWUI_TRACE_MODE=off`. Passed and
aborted tests do not get this screenshot. The stock UI Attachments tab displays
the saved video and screenshot; a trace, when present, opens the trace viewer.
Before a run and after discovery, latest video/screenshot files and private raw
recordings are cleaned with the same selected/orphan-test rules as traces.
Enabled run history copies retained attachments before latest files are replaced.

A plain `mvn test` without `PWUI_TRACE=on` creates none of these artifacts.

### Pick Locator / Inspector

The stock test-server protocol has no Pick Locator action. `PWDEBUG=1` and
`Page.pause()` are supported by Playwright Java for direct debugging, but
`PWDEBUG` must be set before driver startup and enables debugging for the whole
run; the UI server therefore does not enable it implicitly.

For an explicit, local headed-only action, Playwright 1.64+ provides
`Page.pickLocator()`. The library exposes it without adding a Node.js runtime or
accepting commands from the browser:

```java
@Test
void inspectLocator() {
    page.navigate("https://example.com");
    Locator picked = PlaywrightUiTracing.pickLocator(page);
    // Continue with the locator after picking an element in Playwright Inspector.
}
```

Start the UI with `PWUI_HEADED=1`, then run only the test containing this explicit
call. Inspector opens at the call and waits for a selection. Calling the API in
a headless or non-UI run fails immediately with a diagnostic; Playwright older
than 1.64 reports that this API is unsupported. UI Mode Stop interrupts the
waiting run and closes its child driver and browser processes. Ordinary runs do
not open Inspector and do not wait.

### Run history

The server saves each test run in `.playwright-ui/history/<runId>/`. `run.json`
contains its start/end time, selected test IDs, overall status, per-test status,
duration, errors, and relative links to copied attachments. `index.json` lists
the retained runs, newest first. A rerun may replace the latest trace, but it
does not change these run snapshots; historical artifacts remain available
through the existing `/trace/file?path=<absolute path>` route.

`PWUI_HISTORY_LIMIT` sets the number of retained runs (default **10**); `0`
disables history. Rotation removes only run directories marked with the
`playwright-ui-java/run-v1` schema. Foreign files and unrecognized directories
are left untouched. A malformed history entry is ignored or logged and never
prevents test execution or access to the latest trace.

The stock test-server protocol has no run-history browser. History is therefore
exposed as metadata and artifacts through the existing backend routes, without
forking or adding a custom UI frontend.

## Environment variables

Settings are passed only through environment variables, not CLI parameters. The
server forwards them to child JVMs together with the tests.

| Variable | Values | Default | Purpose |
|---|---|---|---|
| `PWUI_BROWSER` | `chromium` \| `firefox` \| `webkit` | `chromium` | Browser for the entire test session. Case-insensitive; an unknown value prints a warning to stderr and falls back to `chromium` |
| `PWUI_HEADED` | `1` | Off (headless) | Show the browser window. Intended for local use; on CI without a display, `launch()` fails |
| `PWUI_TRACE_MODE` | `on` \| `retain-on-failure` \| `off` | `retain-on-failure` | Trace recording policy (see above) |
| `PWUI_VIDEO_MODE` | `on` \| `retain-on-failure` \| `off` | `off` | Independent WebM recording policy |
| `PWUI_HISTORY_LIMIT` | Non-negative integer | `10` | Retained run snapshots; `0` disables history |
| `PWUI_MAVEN_OFFLINE` | `1` | Off | Automatic compilation runs `mvn -o` in offline mode |

`PWUI_TRACE` is the internal master switch for the extension. The UI server sets
it for child JVMs automatically.

Browser selection applies to the entire server session, as does `PWUI_HEADED`;
it cannot be changed from the UI. If a browser is not installed, Playwright Java
may try to download it automatically. To disable automatic downloads, set
`PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`: `launch()` then throws
`PlaywrightException`, every selected test finishes with an error, and the error
is visible in the UI Errors tab. Install browsers with the Playwright Java CLI:

```bash
mvn exec:java -e -D exec.mainClass=com.microsoft.playwright.CLI -D exec.args="install firefox"
```

`install` without arguments installs all three browsers; `install --list` shows
installed browsers.

## Stopping a run

The Stop button terminates the child RunnerMain and marks every started but
unfinished test as `interrupted`; the `runTests` request returns the same
status. Run becomes available again immediately. On Windows, the entire runner
process tree is terminated. On Linux/macOS, a shutdown hook closes browsers
before the JVM is forcibly stopped. Run cancellation is covered by automated
acceptance checks.

## Open in IDE

The Open in VS Code button sends the `open` WebSocket method. The server starts
an external command using the `--open-cmd` template with `{file}`, `{line}`, and
`{column}` placeholders. The file must be inside the project root:

```bash
java ... dev.playwrightui.Main --package demo \
  --open-cmd "cmd /c code -g {file}:{line}"          # VS Code (code is a .cmd file, so cmd /c is required)
java ... dev.playwrightui.Main --package demo \
  --open-cmd "idea64.exe {file}:{line}"              # IntelliJ
```

Without `--open-cmd`, clicks are ignored and one warning is logged.

## How it works

```
Browser ──WS (test-server protocol)──► UiServer (JDK HttpServer + MiniWebSocketServer)
   ▲                                     │ spawn per list/run
   └─ uiMode.html from the driver JAR ◄── ViewerAssets
                                         ▼
                              RunnerMain (child JVM, project classpath)
                                ├─ --list: Launcher.discover → teleReporter events
                                └─ --run:  Launcher.execute → onTestBegin/End/onAttach
                                         PlaywrightUiExtension → trace.zip per test
                                         (.playwright-ui/traces/<b64(uniqueId)>.zip)
```

- The test-server protocol was reconstructed from the Playwright 1.64.0 sources.
  Events use the teleReporter JsonEvent format
  (`onConfigure`/`onProject`/`onBegin`/`onTestBegin`/`onTestEnd`/`onAttach`).
- A JUnit error is passed in `onTestEnd.result.errors` with a full stack trace
  and location. While serving `uiMode.*.js`, the server adds these errors to the
  Errors tab model. The tab works with both an available and a missing trace.zip.
- Runtime-only JUnit children are streamed as additional `onProject` entries
  before their own `onTestBegin`. The server remembers these concrete nodes and
  asks the stock UI to reload the expanded model after a run, which removes
  placeholders without losing the other tests or their results.
- Sources in traces: `serveZipEntry` serves zip entries. If an entry is missing
  (parameterized invocations may not embed sources, and a request may reference
  another test's zip), the file is resolved by `sha1(absolute path)` from the
  project's `.java` files. The stock service worker returns a plain 404 on a
  miss, so the served `sw.bundle.js` is patched to send `/file/` requests to the
  network and reach the server.
- Watch mode: `.java` changes under every configured main/test source root emit
  `testFilesChanged`; newly created root directories are registered dynamically,
  and a failure in one root is logged without disabling the others.
  For Maven launches, before every listTests/runTests the server runs
  `mvn -q [-o] test-compile`. A compilation error broadcasts `onError` to the UI
  and prevents the child JVM from starting. Disable this with
  `--no-auto-compile`; use `PWUI_MAVEN_OFFLINE=1` for Maven offline mode
  (enabled in the demo). The Gradle task delegates compilation to the source
  set's `classes` task before startup and always disables Maven auto-compile.

## Publishing 0.2.0

Release notes are in `CHANGELOG.md`. The `release` profile attaches sources and
Javadoc JARs, signs artifacts with GPG, and builds a Maven Central deployment.
The demo participates in test builds but is excluded from publishing. CI runs
tests on Ubuntu and Windows and separately verifies release artifacts without
signing.

Verify sources and Javadocs without GPG:

```bash
mvn -Prelease -Dgpg.skip=true -DskipTests package
```

Build the separate Gradle plugin and its marker publication locally:

```bash
./gradlew -p playwright-ui-gradle-plugin publishToMavenLocal
```

The Gradle plugin's public distribution channel is the
[Gradle Plugin Portal](https://plugins.gradle.org/plugin/io.github.pavellavrinovich.playwright-ui),
not Maven Central. Create a Portal account and an API key, then provide them via
`GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET` environment variables or the
corresponding `gradle.publish.key` and `gradle.publish.secret` Gradle properties
in the user home. Never commit these credentials.

Validate the Portal publication without uploading artifacts:

```bash
./gradlew -p playwright-ui-gradle-plugin publishPlugins --validate-only
```

This validation also requires valid Portal credentials. After the local build,
`validatePlugins`, Maven/Gradle fixtures, and the no-upload validation pass,
publish manually with:

```bash
./gradlew -p playwright-ui-gradle-plugin publishPlugins
```

Ordinary builds never run `publishPlugins`. Portal approval may take time. Wait
until the plugin page shows the release version, then include both the Maven
Central and Plugin Portal links in the same GitHub Release. The post-release
GitHub workflow must check both availability and the published plugin version
before creating the release.

Publishing the Maven artifacts requires a Central user token in `~/.m2/settings.xml` under the
`central` server ID and a public GPG key uploaded to a keyserver. Upload a
deployment with:

```bash
mvn -Prelease clean deploy
```

If multiple GPG installations are present, pass the desired executable
explicitly: `-Dgpg.executable="C:\Program Files\GnuPG\bin\gpg.exe"`. After
successful validation, click **Publish** at
https://central.sonatype.com/publishing/deployments.

After both Maven Central and the Plugin Portal show the release version, run the
**GitHub Release** workflow manually from **Actions → GitHub Release → Run
workflow**. Enter `version` as `X.Y.Z` without the `v` prefix. Keep `dry_run`
enabled for the first run: it checks the existing `vX.Y.Z` tag, both Maven
artifacts, the Plugin Portal version, and the changelog section, then prints the
release notes without changing GitHub Releases.

The same check is available locally:

```bash
./scripts/prepare-github-release.sh 0.2.0 target/release-notes-0.2.0.md
```

After a successful dry-run, run the workflow again with `dry_run` disabled. It
creates `Playwright UI for Java X.Y.Z` from the existing tag. If that release
already exists, the workflow updates only its title and notes; existing assets
are retained and no duplicate release is created. Missing artifacts, a different
Plugin Portal version, or a missing changelog section stop the workflow before
any release change. Artifact checks retry a bounded number of times to allow for
repository synchronization.

## MVP limitations

- The browser is selected only through `PWUI_BROWSER` for the entire session
  (Chromium / Firefox / WebKit). Only localhost is supported. Verified on
  Windows with Playwright 1.65.1.

## Contract tests and version matrix

`mvn -o test` from the repository root runs:

- `lib`: unit tests;
- `demo` → `e2e.UiProtocolE2ETest`: protocol-level E2E that starts
  `dev.playwrightui.Main` as a subprocess with `--no-auto-compile` and
  `PWUI_TRACE_MODE=on`. It covers the `listTests` tree, `runTests`
  (18 concrete tests: 12 passed / 5 failed / 1 skipped), independent
  parameterized/repeated/dynamic nodes, single-invocation reruns, inherited JUnit
  tags and tag-filtered subset runs, `AssertionFailedError` in `onTestEnd`, and
  per-node trace.zip files containing `trace.trace`;
- `demo` → `e2e.CustomContextTracingE2ETest`: user-owned Playwright fixtures,
  real actions/DOM/network traces, duplicate and existing-tracing diagnostics,
  all trace policies, independent video retention and failure screenshots,
  user-owned WebM finalization, the headless Pick Locator guard, repeated runs,
  independent run-history artifacts, and inert plain-JUnit execution;
- `demo` → `e2e.UiProtocolContractTest`: HTTP/WS contract covering `/`,
  `/trace/uiMode.html`, `/trace/file?path=`, and
  `/trace/file/<entry>?trace=` routes; the `initialize`/`ping`/`watch`/`open`/
  `stopTests`/`listTests`/`runTests` WebSocket methods; the `onTestBegin`/
  `onTestEnd`/`onError`/`testFilesChanged` events; and the `onTestEnd` JSON shape.
- `demo` → `e2e.SourceRootsE2ETest`: an additional test root with a space in its
  path, including discovery, location, watch, Source, Open in IDE, run, and trace.

The Gradle fixture is checked separately with the commands in the Gradle
section above. It compiles through Gradle, starts the plugin task, discovers and
runs a real Playwright test, and validates the attached trace archive.

The `demo.*` and `customfixture.*` classes are server fixtures and are **not**
executed directly by Surefire. The `demo.*` fixtures have no library-provided
`page` without `PWUI_TRACE=on`; `customfixture.*` owns its browser lifecycle.
The E2E classes use the `e2e` package so discovery with `--package demo` does
not find the E2E suite itself.

UI rendering is checked with browser smoke tests: result attachments open in the
stock UI, and headed Pick Locator waits for an explicit action until Stop closes
the run and its child browser processes.

### Verified versions

| Component | Version | Status |
|---|---|---|
| Playwright (`com.microsoft.playwright`) | 1.61.0 | 28/28 (`mvn clean test -Dplaywright.version=1.61.0`) + browser smoke |
| Playwright | 1.63.0 | 28/28 (`mvn clean test -Dplaywright.version=1.63.0`) |
| Playwright | 1.64.0 | 45/45 (`mvn -o clean test`) + browser smoke |
| Playwright | 1.65.1 | 51/51 (`mvn -o clean test`) + Gradle list/run/trace fixture |
| Playwright | 1.32.0, 1.40.0, 1.48.0, 1.55.0, 1.56.0, 1.60.0 | Not supported by the current `ViewerAssets`: older driver JAR asset layout |
| Playwright | Other versions | Not tested |
| JUnit Jupiter | 5.12.1 | Tested (parent POM default) |
| JUnit Jupiter | 6.0.3 | Tested (`-Djunit.version=6.0.3 -Djunit.platform.version=6.0.3`) |
| junit-platform-launcher | 1.12.1 / 6.0.3 | 1.12.1 is the default; 6.0.3 is used with Jupiter 6.0.3 |

The minimum verified Playwright version is **1.61.0**. Versions up to and
including 1.60.0 cannot start `Main`: their assets are located in
platform-specific driver bundle subdirectories, while the current
`ViewerAssets` looks for the shared `driver/package/lib/vite/traceViewer/`
path. This is a limitation of the current asset extraction implementation, not
a result of WebSocket protocol testing.

Override versions with the `playwright.version`, `junit.version`, and
`junit.platform.version` properties in the parent POM. Always run `clean` when
changing `playwright.version` between runs: otherwise incremental compilation
may leave classes compiled against a different Playwright version and cause
`NoSuchMethodError`.

### Platforms

| Platform | Status |
|---|---|
| Windows | Verified |
| Linux / macOS | **Not verified locally** (the code is cross-platform: `taskkill` is Windows-only, `mvn.cmd`/`mvn` and `pathSeparator` are platform-aware); CI runs the test suite on Ubuntu |
