package dev.playwrightui.gradle;

import org.gradle.api.provider.Property;

public abstract class PlaywrightUiOptions {
    public abstract Property<String> getTestsPackage();

    public abstract Property<Integer> getPort();

    public abstract Property<Boolean> getNoOpen();

    public abstract Property<String> getOpenCmd();

    public abstract Property<Boolean> getNoAutoCompile();

    public abstract Property<String> getSourceSet();

    public abstract Property<Boolean> getAllowExternalSourceRoots();
}
