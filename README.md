# playwright-ui-java

Playwright **UI Mode for Java** (JUnit 5): a local web interface with a test
explorer, selected test runs, live statuses, and time-travel debugging with
traces — without Node.js or `@playwright/test`.

The frontend is the stock `uiMode.html` / Trace Viewer extracted from the
Playwright driver version used by the project. The backend is Java: the
test-server protocol over WebSocket, with discovery and runs through the JUnit
Platform Launcher in a child JVM.

Version **0.1.0** is available on Maven Central.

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
and Playwright 1.64.0.

## Using it in your project

Add the dependency and plugin declaration to `pom.xml`. Playwright and JUnit 5
must already be present among the project's test dependencies:

```xml
<dependency>
  <groupId>io.github.pavellavrinovich</groupId>
  <artifactId>playwright-ui-lib</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
```

```xml
<build>
  <plugins>
    <plugin>
      <groupId>io.github.pavellavrinovich</groupId>
      <artifactId>playwright-ui-maven-plugin</artifactId>
      <version>0.1.0</version>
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

`PWUI_TRACE=on` is the master switch for the extension. Without it, the
extension does not initialize `browser`, `context`, or `page`. The UI server
sets it automatically for child JVMs. For a direct `mvn test`, set it in the
environment or in Surefire's `environmentVariables` configuration.

### Trace policy: `PWUI_TRACE_MODE`

`PWUI_TRACE_MODE` controls trace recording. The server passes it from its own
environment to child JVMs:

| Value | Behavior |
|---|---|
| `retain-on-failure` (**default**) | Always calls `tracing.start`; saves a zip only for failed tests and calls `tracing.stop()` without a zip for passed tests |
| `on` | Saves a zip for every test |
| `off` | Creates browser/context/page but does not call `tracing.start`; no zips are produced. Runner report errors remain available in the UI Errors tab |

To see steps for successful UI runs as well, start the server with
`PWUI_TRACE_MODE=on`:

```powershell
$env:PWUI_TRACE_MODE = "on"
mvn playwright-ui:run "-Dplaywright-ui.package=com.example.tests"
```

An unknown value falls back to `retain-on-failure`. A parameterized method has
one trace for all invocations: the filename is the base64url-encoded
**normalized** uniqueId without the `[test-template-invocation:#N]` suffix, and
a failed invocation overwrites the method's trace file.

A missing zip does not break the UI: the frontend shows an empty trace model,
Source and Errors continue to work, and a request for a missing file
(`/trace/file?path=<zip>`) returns **404**.

Directory cleanup: after every `listTests`, the server removes files from
`.playwright-ui/traces/` whose base64url names decode to uniqueIds absent from
the latest discovery, such as traces of renamed or deleted tests. Files with an
unrecognized format are left untouched. Before each run, traces for the selected
tests are cleared so a passed test cannot inherit a zip from a previous run.

## Environment variables

Settings are passed only through environment variables, not CLI parameters. The
server forwards them to child JVMs together with the tests.

| Variable | Values | Default | Purpose |
|---|---|---|---|
| `PWUI_BROWSER` | `chromium` \| `firefox` \| `webkit` | `chromium` | Browser for the entire test session. Case-insensitive; an unknown value prints a warning to stderr and falls back to `chromium` |
| `PWUI_HEADED` | `1` | Off (headless) | Show the browser window. Intended for local use; on CI without a display, `launch()` fails |
| `PWUI_TRACE_MODE` | `on` \| `retain-on-failure` \| `off` | `retain-on-failure` | Trace recording policy (see above) |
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
- Sources in traces: `serveZipEntry` serves zip entries. If an entry is missing
  (parameterized invocations may not embed sources, and a request may reference
  another test's zip), the file is resolved by `sha1(absolute path)` from the
  project's `.java` files. The stock service worker returns a plain 404 on a
  miss, so the served `sw.bundle.js` is patched to send `/file/` requests to the
  network and reach the server.
- Watch mode: `.java` changes under `src/test/java` emit `testFilesChanged`.
  Before every listTests/runTests, the server runs `mvn -q [-o] test-compile`.
  A compilation error broadcasts `onError` to the UI and prevents the child JVM
  from starting. Disable this with `--no-auto-compile`; use
  `PWUI_MAVEN_OFFLINE=1` for Maven offline mode (enabled in the demo).

## Publishing 0.1.0

Version 0.1.0 is published on Maven Central. Release notes are in
`CHANGELOG.md`. The `release` profile attaches sources and Javadoc JARs, signs
artifacts with GPG, and builds a Maven Central deployment. The demo participates
in test builds but is excluded from publishing. CI runs tests on Ubuntu and
Windows and separately verifies release artifacts without signing.

Verify sources and Javadocs without GPG:

```bash
mvn -Prelease -Dgpg.skip=true -DskipTests package
```

Publishing requires a Central user token in `~/.m2/settings.xml` under the
`central` server ID and a public GPG key uploaded to a keyserver. Upload a
deployment with:

```bash
mvn -Prelease clean deploy
```

If multiple GPG installations are present, pass the desired executable
explicitly: `-Dgpg.executable="C:\Program Files\GnuPG\bin\gpg.exe"`. After
successful validation, click **Publish** at
https://central.sonatype.com/publishing/deployments.

## MVP limitations

- The browser is selected only through `PWUI_BROWSER` for the entire session
  (Chromium / Firefox / WebKit). Only localhost is supported. Verified on
  Windows with Playwright 1.64.0.
- `@ParameterizedTest` and `@RepeatedTest` appear as one method node in the
  explorer. All invocations run together, their status is aggregated, and
  individual invocations are not displayed. `@TestFactory` children are not
  expanded in the explorer, but discovery continues to work.

## Contract tests and version matrix

`mvn -o test` from the repository root runs:

- `lib`: unit tests;
- `demo` → `e2e.UiProtocolE2ETest`: protocol-level E2E that starts
  `dev.playwrightui.Main` as a subprocess with `--no-auto-compile` and
  `PWUI_TRACE_MODE=on`. It covers the `listTests` tree, `runTests`
  (6 passed / 2 failed), `AssertionFailedError` in `onTestEnd`, and trace.zip
  containing `trace.trace`;
- `demo` → `e2e.UiProtocolContractTest`: HTTP/WS contract covering `/`,
  `/trace/uiMode.html`, `/trace/file?path=`, and
  `/trace/file/<entry>?trace=` routes; the `initialize`/`ping`/`watch`/`open`/
  `stopTests`/`listTests`/`runTests` WebSocket methods; the `onTestBegin`/
  `onTestEnd`/`onError`/`testFilesChanged` events; and the `onTestEnd` JSON shape.

The `demo.*` classes are server fixtures and are **not** executed by Surefire:
without `PWUI_TRACE=on`, they have no `page`. The E2E classes use the `e2e`
package so discovery with `--package demo` does not find the E2E suite itself.

UI rendering is checked with a manual smoke test: open the UI, run a test, and
click it.

### Verified versions

| Component | Version | Status |
|---|---|---|
| Playwright (`com.microsoft.playwright`) | 1.61.0 | 28/28 (`mvn clean test -Dplaywright.version=1.61.0`) + browser smoke |
| Playwright | 1.63.0 | 28/28 (`mvn clean test -Dplaywright.version=1.63.0`) |
| Playwright | 1.64.0 | 28/28 (`mvn -o clean test`) + browser smoke |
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
