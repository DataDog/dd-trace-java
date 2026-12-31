package datadog.trace.instrumentation.maven3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenExecutionListenerTest {
  @TempDir
  Path projectDir;

  @Test
  void includesKotlinPluginAndCompileExecutionSourceDirsAndExcludesBuildDir() {
    File basedir = projectDir.toFile();
    File buildDir = new File(basedir, "target");
    File javaSrc = new File(basedir, "src/main/java");
    File pluginKotlinSrc = new File(basedir, "src/main/kotlin");
    File executionKotlinSrc = new File(basedir, "src/main/extra-kotlin");
    File generatedKotlinSrc = new File(buildDir, "generated-sources/kotlin");
    File testKotlinSrc = new File(basedir, "src/test/kotlin");

    Plugin kotlinPlugin = new Plugin();
    kotlinPlugin.setGroupId("org.jetbrains.kotlin");
    kotlinPlugin.setArtifactId("kotlin-maven-plugin");
    kotlinPlugin.setConfiguration(
        sourceDirsConfig(
            "src/main/kotlin",
            javaSrc.getAbsolutePath(),
            "target/generated-sources/kotlin"
        )
    );

    PluginExecution compileExecution = new PluginExecution();
    compileExecution.setId("compile");
    compileExecution.addGoal("compile");
    compileExecution.setConfiguration(
        sourceDirsConfig(
            executionKotlinSrc.getAbsolutePath(),
            "src/main/kotlin",
            generatedKotlinSrc.getAbsolutePath()
        )
    );

    PluginExecution testCompileExecution = new PluginExecution();
    testCompileExecution.setId("test-compile");
    testCompileExecution.addGoal("test-compile");
    testCompileExecution.setConfiguration(sourceDirsConfig(testKotlinSrc.getAbsolutePath()));

    kotlinPlugin.addExecution(compileExecution);
    kotlinPlugin.addExecution(testCompileExecution);

    MavenProject project = createProject(basedir, javaSrc, buildDir, kotlinPlugin);

    List<File> codeSourceRoots = MavenExecutionListener.getCodeSourceRoots(project);

    assertEquals(Arrays.asList(javaSrc, pluginKotlinSrc, executionKotlinSrc), codeSourceRoots);
  }

  @Test
  void returnsStandardSourceRootsWhenKotlinPluginIsAbsent() {
    File basedir = projectDir.toFile();
    File buildDir = new File(basedir, "target");
    File javaSrc = new File(basedir, "src/main/java");
    File generatedJavaSrc = new File(buildDir, "generated-sources/annotations");

    MavenProject project = createProject(basedir, javaSrc, buildDir, null);
    project.addCompileSourceRoot(generatedJavaSrc.getAbsolutePath());

    List<File> codeSourceRoots = MavenExecutionListener.getCodeSourceRoots(project);

    assertEquals(Collections.singletonList(javaSrc), codeSourceRoots);
  }

  private static MavenProject createProject(
      File basedir,
      File sourceDir,
      File buildDir,
      Plugin plugin
  ) {
    Build build = new Build();
    build.setSourceDirectory(sourceDir.getAbsolutePath());
    build.setDirectory(buildDir.getAbsolutePath());
    if (plugin != null) {
      build.addPlugin(plugin);
    }

    Model model = new Model();
    model.setBuild(build);

    MavenProject project = new MavenProject(model);
    project.setFile(new File(basedir, "pom.xml"));
    project.addCompileSourceRoot(sourceDir.getAbsolutePath());
    return project;
  }

  private static Xpp3Dom sourceDirsConfig(String... dirs) {
    Xpp3Dom config = new Xpp3Dom("configuration");
    Xpp3Dom sourceDirs = new Xpp3Dom("sourceDirs");
    for (String dir : dirs) {
      Xpp3Dom sourceDir = new Xpp3Dom("sourceDir");
      sourceDir.setValue(dir);
      sourceDirs.addChild(sourceDir);
    }
    config.addChild(sourceDirs);
    return config;
  }
}
