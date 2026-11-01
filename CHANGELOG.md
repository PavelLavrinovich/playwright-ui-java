# Changelog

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
