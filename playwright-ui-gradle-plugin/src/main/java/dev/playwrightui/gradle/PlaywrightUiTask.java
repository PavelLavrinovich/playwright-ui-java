package dev.playwrightui.gradle;

import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;

import java.util.ArrayList;
import java.util.List;

public abstract class PlaywrightUiTask extends JavaExec {
    @Input
    public abstract org.gradle.api.provider.Property<String> getTestsPackage();

    @Input
    public abstract org.gradle.api.provider.Property<Integer> getPort();

    @Input
    public abstract org.gradle.api.provider.Property<Boolean> getNoOpen();

    @Input
    public abstract org.gradle.api.provider.Property<String> getOpenCmd();

    @Input
    public abstract org.gradle.api.provider.Property<Boolean> getNoAutoCompile();

    @Input
    public abstract org.gradle.api.provider.Property<String> getSourceSet();

    @Input
    public abstract org.gradle.api.provider.Property<Boolean> getAllowExternalSourceRoots();

    @Input
    public abstract org.gradle.api.provider.ListProperty<String> getTestSourceRoots();

    @Input
    public abstract org.gradle.api.provider.ListProperty<String> getMainSourceRoots();

    @Override
    public void exec() {
        SourceSetContainer sourceSets = getProject().getExtensions().getByType(SourceSetContainer.class);
        if (!sourceSets.getNames().contains(getSourceSet().get()))
            throw new IllegalArgumentException("Unknown source set: " + getSourceSet().get());

        List<String> arguments = new ArrayList<>(List.of(
                "--package", getTestsPackage().get(),
                "--port", getPort().get().toString(),
                "--no-auto-compile"));
        if (getNoOpen().get()) arguments.add("--no-open");
        if (!getOpenCmd().get().isBlank())
            arguments.addAll(List.of("--open-cmd", getOpenCmd().get()));
        for (String root : getTestSourceRoots().get())
            arguments.addAll(List.of("--test-source-root", root));
        for (String root : getMainSourceRoots().get())
            arguments.addAll(List.of("--main-source-root", root));
        if (getAllowExternalSourceRoots().get()) arguments.add("--allow-external-source-roots");

        setArgs(arguments);
        super.exec();
    }
}
