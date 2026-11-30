package dev.playwrightui;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Video;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

final class TestArtifacts {
    record RecordedVideo(Video video, Path rawPath) {}

    private TestArtifacts() {}

    static PlaywrightUiExtension.TraceMode videoMode() {
        String value = System.getenv("PWUI_VIDEO_MODE");
        if (value == null) return PlaywrightUiExtension.TraceMode.OFF;
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "on" -> PlaywrightUiExtension.TraceMode.ON;
            case "retain-on-failure" -> PlaywrightUiExtension.TraceMode.RETAIN_ON_FAILURE;
            default -> PlaywrightUiExtension.TraceMode.OFF;
        };
    }

    static Browser.NewContextOptions newContextOptions(String uniqueId) {
        if (videoMode() == PlaywrightUiExtension.TraceMode.OFF) return null;
        return new Browser.NewContextOptions().setRecordVideoDir(TraceStore.videoRecordingDir(uniqueId));
    }

    static List<RecordedVideo> beforeClose(String uniqueId, boolean failed, BrowserContext context) {
        List<RecordedVideo> videos = new ArrayList<>();
        try {
            Page capture = null;
            for (Page page : context.pages()) {
                if (page.isClosed()) continue;
                if (capture == null) capture = page;
                if (videoMode() != PlaywrightUiExtension.TraceMode.OFF && page.video() != null) {
                    Video video = page.video();
                    videos.add(new RecordedVideo(video, video.path()));
                }
            }
            if (failed && capture != null) {
                Path screenshot = TraceStore.screenshotPath(uniqueId);
                Files.createDirectories(screenshot.getParent());
                capture.screenshot(new Page.ScreenshotOptions().setFullPage(true).setPath(screenshot));
            }
        } catch (Exception e) {
            System.err.println("pwui: cannot capture artifacts for " + uniqueId + ": " + e);
        }
        return videos;
    }

    static boolean retainVideo(boolean failed) {
        PlaywrightUiExtension.TraceMode mode = videoMode();
        return mode == PlaywrightUiExtension.TraceMode.ON
                || (mode == PlaywrightUiExtension.TraceMode.RETAIN_ON_FAILURE && failed);
    }

    static void afterClose(String uniqueId, List<RecordedVideo> videos, boolean retain,
                           boolean libraryOwned) {
        for (int i = 0; i < videos.size(); i++) {
            RecordedVideo recorded = videos.get(i);
            boolean shouldSave = retain && i == 0;
            boolean success = false;
            try {
                if (shouldSave) {
                    Path target = TraceStore.videoPath(uniqueId);
                    Files.createDirectories(target.getParent());
                    if (libraryOwned) recorded.video().saveAs(target);
                    else Files.copy(recorded.rawPath(), target, StandardCopyOption.REPLACE_EXISTING);
                    success = true;
                }
                if (libraryOwned && (!shouldSave || success)) recorded.video().delete();
            } catch (Exception e) {
                System.err.println("pwui: cannot finalize video for " + uniqueId + ": " + e);
            }
        }
        if (libraryOwned) TraceStore.deleteVideoRecording(TraceStore.videosDir(), uniqueId);
    }
}
