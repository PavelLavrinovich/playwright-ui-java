package dev.playwrightui.gradle;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;

import java.io.File;
import java.util.List;

public class PlaywrightUiPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        project.getPlugins().apply(JavaPlugin.class);
        SourceSetContainer sourceSets = project.getExtensions()
                .getByType(JavaPluginExtension.class).getSourceSets();
        PlaywrightUiOptions options = project.getExtensions()
                .create("playwrightUi", PlaywrightUiOptions.class);
        options.getTestsPackage().convention("");
        options.getPort().convention(0);
        options.getNoOpen().convention(false);
        options.getOpenCmd().convention("");
        options.getNoAutoCompile().convention(false);
        options.getSourceSet().convention(SourceSet.TEST_SOURCE_SET_NAME);
        options.getAllowExternalSourceRoots().convention(false);

        project.getTasks().register("playwrightUi", PlaywrightUiTask.class, task -> {
            task.setGroup("verification");
            task.setDescription("Starts Playwright UI Mode for the selected test source set.");
            task.getTestsPackage().convention(options.getTestsPackage());
            task.getPort().convention(options.getPort());
            task.getNoOpen().convention(options.getNoOpen());
            task.getOpenCmd().convention(options.getOpenCmd());
            task.getNoAutoCompile().convention(options.getNoAutoCompile());
            task.getSourceSet().convention(options.getSourceSet());
            task.getAllowExternalSourceRoots().convention(options.getAllowExternalSourceRoots());
            task.getMainClass().convention("dev.playwrightui.Main");
            task.setWorkingDir(project.getProjectDir());

            Provider<SourceSet> selectedSourceSet = task.getSourceSet().map(name -> {
                SourceSet sourceSet = sourceSets.findByName(name);
                if (sourceSet == null) throw new IllegalArgumentException("Unknown source set: " + name);
                return sourceSet;
            });
            task.setClasspath(project.files(selectedSourceSet.map(SourceSet::getRuntimeClasspath)));
            task.getTestSourceRoots().set(selectedSourceSet.map(
                    sourceSet -> paths(sourceSet.getJava().getSrcDirs())));
            task.getMainSourceRoots().set(sourceSets.named(SourceSet.MAIN_SOURCE_SET_NAME).map(
                    sourceSet -> paths(sourceSet.getJava().getSrcDirs())));
            task.dependsOn(task.getNoAutoCompile().zip(selectedSourceSet,
                    (noAutoCompile, sourceSet) -> noAutoCompile
                            ? List.of()
                            : List.of(sourceSet.getClassesTaskName())));
        });
    }

    private static List<String> paths(Iterable<File> files) {
        java.util.ArrayList<String> paths = new java.util.ArrayList<>();
        for (File file : files) paths.add(file.getAbsolutePath());
        return List.copyOf(paths);
    }
}
