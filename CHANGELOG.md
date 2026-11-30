# Changelog

## [0.2.0] - 2026-11-30

### Added

- Independent UI nodes, statuses, errors, reruns and traces for parameterized, repeated and dynamic JUnit tests.
- JUnit class and method tags in the stock UI, including tag-filtered runs.
- Trace recording for existing Playwright fixtures through `PlaywrightUiTracing.register(context)` without creating library-owned browser resources.
- Configurable run history with retained traces and copied attachments.
- Video recording, failure screenshots and their delivery as standard UI attachments.
- Explicit headed Pick Locator support through `PlaywrightUiTracing.pickLocator(page)`.
- Configurable main and test source roots for discovery, watch, source locations and Open in IDE, including additional Maven source roots.
- Separate Gradle plugin with the `playwrightUi` task, source-set classpath and Gradle-managed test compilation.
- Maven and Gradle fixtures covering real browser runs and trace attachments.

### Changed

- Errors now come directly from the JUnit report and remain visible without a trace; the synthetic `page.evaluate` error step was removed.
- Verified Playwright Java compatibility updated to 1.65.1.

### Known limitations

- Run history is stored as metadata and artifacts; the stock UI has no history browser.
- Linux and macOS support is being validated; Windows is the primary verified platform for this release.

## [0.1.0] - 2026-11-01

### Added

- Local Playwright UI Mode for Java 17+ projects using JUnit 5, without a Node.js runtime.
- JUnit test discovery, selected and full runs, live statuses, output and run cancellation.
- Stock Playwright UI Mode and Trace Viewer assets loaded from the project's Playwright driver.
- Per-test traces with `on`, `retain-on-failure` and `off` policies.
- Watch notifications and automatic Maven test compilation before discovery and runs.
- Chromium, Firefox and WebKit selection plus headed mode through environment variables.
- Source locations, error details and configurable Open in IDE commands.
- `playwright-ui:run` Maven goal for launching against the current project's test classpath.
- Unit and protocol-level E2E coverage, including real browser runs.

### Known limitations

- Parameterized and repeated invocations are aggregated; dynamic tests are not expanded.
- JUnit tags are not exposed in the UI.
- Existing Playwright fixtures require integration with `PlaywrightUiExtension` to record traces.
- Run history, separate video/screenshot attachments and Pick Locator are not implemented.
- Linux and macOS support is being validated; Windows is the primary verified platform for this release.
