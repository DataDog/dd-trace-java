package datadog.trace.instrumentation.maven3;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.domain.BuildModuleLayout;
import datadog.trace.api.civisibility.domain.BuildModuleSettings;
import datadog.trace.api.civisibility.domain.JavaAgent;
import datadog.trace.api.civisibility.domain.SourceSet;
import datadog.trace.api.civisibility.events.BuildEventsHandler;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.maven.execution.AbstractExecutionListener;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MavenExecutionListener extends AbstractExecutionListener {
  private static final Logger log = LoggerFactory.getLogger(MavenExecutionListener.class);
  private static final String KOTLIN_MAVEN_PLUGIN_KEY = "org.jetbrains.kotlin:kotlin-maven-plugin";
  private static final String TESTS_SKIPPED_BY_CONFIGURATION_REASON =
      "Tests were skipped by Maven configuration";
  private final BuildEventsHandler<MavenExecutionRequest> buildEventsHandler;

  public MavenExecutionListener(BuildEventsHandler<MavenExecutionRequest> buildEventsHandler) {
    this.buildEventsHandler = buildEventsHandler;
  }

  @Override
  public void sessionEnded(ExecutionEvent event) {
    MavenSession session = event.getSession();
    MavenExecutionRequest request = session.getRequest();

    MavenExecutionResult result = session.getResult();
    if (result.hasExceptions()) {
      Throwable exception = MavenUtils.getException(result);
      buildEventsHandler.onTestSessionFail(request, exception);
    }

    buildEventsHandler.onTestSessionFinish(request);
  }

  @Override
  public void mojoSkipped(ExecutionEvent event) {
    MojoExecution mojoExecution = event.getMojoExecution();
    if (MavenUtils.isTestExecution(mojoExecution)) {
      MavenSession session = event.getSession();
      MavenExecutionRequest request = session.getRequest();
      MavenProject project = event.getProject();
      String moduleName = MavenUtils.getUniqueModuleName(project, mojoExecution);

      mojoStarted(event);
      buildEventsHandler.onTestModuleSkip(request, moduleName, null);
      mojoSucceeded(event);
    } else {
      mojoStarted(event);
      mojoSucceeded(event);
    }
  }

  @Override
  public void mojoStarted(ExecutionEvent event) {
    MojoExecution mojoExecution = event.getMojoExecution();
    MavenSession session = event.getSession();
    MavenExecutionRequest request = session.getRequest();
    MavenProject project = event.getProject();
    String moduleName = MavenUtils.getUniqueModuleName(project, mojoExecution);

    if (!MavenUtils.isTestExecution(mojoExecution)) {
      Map<String, Object> additionalTags = new HashMap<>();
      additionalTags.put("project", project.getName());
      additionalTags.put("plugin", mojoExecution.getArtifactId());
      additionalTags.put("execution", mojoExecution.getExecutionId());
      buildEventsHandler.onBuildTaskStart(request, moduleName, additionalTags);
      return;
    }

    Build build = project.getBuild();
    SourceSet classes =
        getSourceSet(SourceSet.Type.CODE, getCodeSourceRoots(project), build.getOutputDirectory());
    SourceSet tests = getSourceSet(
        SourceSet.Type.TEST,
        getSourceRoots(
            build.getTestSourceDirectory(),
            project.getTestCompileSourceRoots(),
            build.getDirectory(),
            project.getBasedir()
        ),
        build.getTestOutputDirectory()
    );
    BuildModuleLayout moduleLayout = new BuildModuleLayout(Arrays.asList(classes, tests));

    Path forkedJvmPath = MavenUtils.getForkedJvmPath(session, mojoExecution);
    List<Path> classpath = MavenUtils.getClasspath(session, mojoExecution);
    String executionId = mojoExecution.getPlugin().getArtifactId()
        + ":"
        + mojoExecution.getGoal()
        + ":"
        + mojoExecution.getExecutionId();
    Map<String, Object> additionalTags = Collections.singletonMap(Tags.TEST_EXECUTION, executionId);
    JavaAgent jacocoAgent = MavenUtils.getJacocoAgent(session, project, mojoExecution);

    BuildModuleSettings moduleSettings = buildEventsHandler.onTestModuleStart(
        request,
        moduleName,
        moduleLayout,
        forkedJvmPath,
        classpath,
        jacocoAgent,
        additionalTags
    );

    String forkCount = MavenUtils.getConfigurationValue(session, mojoExecution, "forkCount");
    if ("0".equals(forkCount)) {
      log.warn(
          "Tests execution {} does not run in a forked JVM, this configuration is not supported",
          executionId
      );
      return;
    }

    Map<String, String> systemProperties = moduleSettings.getSystemProperties();
    MavenProjectConfigurator.INSTANCE.configureTracer(
        session,
        project,
        mojoExecution,
        systemProperties,
        Config.get()
    );
  }

  @Nullable
  private SourceSet getSourceSet(SourceSet.Type type, List<File> sources, String output) {
    if (sources.isEmpty() || output == null) {
      return null;
    }
    return new SourceSet(type, sources, Collections.singleton(new File(output)));
  }

  /**
   * Returns the main source roots of a Maven project, including {@code <sourceDirs>} configured on
   * {@code org.jetbrains.kotlin:kotlin-maven-plugin} (which are not added to {@link
   * MavenProject#getCompileSourceRoots()} in mixed Java+Kotlin Maven setups).
   */
  static List<File> getCodeSourceRoots(MavenProject project) {
    Build build = project.getBuild();
    List<String> compileSourceRoots = new ArrayList<>();
    if (project.getCompileSourceRoots() != null) {
      compileSourceRoots.addAll(project.getCompileSourceRoots());
    }
    compileSourceRoots.addAll(getKotlinCompileSourceRoots(project));
    return getSourceRoots(
        build.getSourceDirectory(),
        compileSourceRoots,
        build.getDirectory(),
        project.getBasedir()
    );
  }

  private static List<String> getKotlinCompileSourceRoots(MavenProject project) {
    Plugin kotlinPlugin = project.getPlugin(KOTLIN_MAVEN_PLUGIN_KEY);
    if (kotlinPlugin == null) {
      return Collections.emptyList();
    }
    List<String> sourceDirs = new ArrayList<>();
    collectSourceDirs(kotlinPlugin.getConfiguration(), sourceDirs);
    List<PluginExecution> executions = kotlinPlugin.getExecutions();
    if (executions != null) {
      for (PluginExecution execution : executions) {
        List<String> goals = execution.getGoals();
        if (goals != null && goals.contains("compile")) {
          collectSourceDirs(execution.getConfiguration(), sourceDirs);
        }
      }
    }
    return sourceDirs;
  }

  private static void collectSourceDirs(@Nullable Object configuration, List<String> target) {
    if (!(configuration instanceof Xpp3Dom)) {
      return;
    }
    Xpp3Dom sourceDirs = ((Xpp3Dom) configuration).getChild("sourceDirs");
    if (sourceDirs == null) {
      return;
    }
    for (Xpp3Dom child : sourceDirs.getChildren()) {
      String value = child.getValue();
      if (value != null) {
        String trimmed = value.trim();
        if (!trimmed.isEmpty()) {
          target.add(trimmed);
        }
      }
    }
  }

  /**
   * Returns the source roots of a module that are checked in: the configured source directory and
   * the source roots added by plugins (e.g. Kotlin or build-helper), except the ones inside the
   * build directory (generated sources).
   */
  private static List<File> getSourceRoots(
      @Nullable String sourceDirectory,
      @Nullable List<String> compileSourceRoots,
      @Nullable String buildDirectory,
      @Nullable File basedir
  ) {
    Set<File> sourceRoots = new LinkedHashSet<>();
    if (sourceDirectory != null) {
      sourceRoots.add(resolveFile(sourceDirectory, basedir));
    }
    if (compileSourceRoots != null) {
      Path buildPath = buildDirectory != null
          ? resolveFile(buildDirectory, basedir).toPath().toAbsolutePath().normalize()
          : null;
      for (String compileSourceRoot : compileSourceRoots) {
        if (compileSourceRoot == null || compileSourceRoot.isEmpty()) {
          continue;
        }
        File sourceRoot = resolveFile(compileSourceRoot, basedir);
        if (buildPath == null
            || !sourceRoot.toPath().toAbsolutePath().normalize().startsWith(buildPath)) {
          sourceRoots.add(sourceRoot);
        }
      }
    }
    return new ArrayList<>(sourceRoots);
  }

  private static File resolveFile(String path, @Nullable File basedir) {
    File file = new File(path);
    if (!file.isAbsolute() && basedir != null) {
      file = new File(basedir, path);
    }
    return file.toPath().normalize().toFile();
  }

  @Override
  public void mojoSucceeded(ExecutionEvent event) {
    MojoExecution mojoExecution = event.getMojoExecution();
    MavenSession session = event.getSession();
    MavenExecutionRequest request = session.getRequest();
    MavenProject project = event.getProject();
    String moduleName = MavenUtils.getUniqueModuleName(project, mojoExecution);

    if (MavenUtils.isTestExecution(mojoExecution)) {
      // Surefire/Failsafe complete successfully when explicitly configured to skip tests;
      // Maven does not send mojoSkipped for these executions. Read the resolved plugin
      // configuration, since a POM can override the command-line skip properties.
      if (Boolean.parseBoolean(MavenUtils.getConfigurationValue(session, mojoExecution, "skipTests")
          )
          || Boolean.parseBoolean(MavenUtils.getConfigurationValue(session, mojoExecution, "skip"))
          || (("maven-surefire-plugin".equals(mojoExecution.getArtifactId())
          || "maven-failsafe-plugin".equals(mojoExecution.getArtifactId()))
          && Boolean.parseBoolean(MavenUtils.getConfigurationValue(
              session,
              mojoExecution,
              "skipExec"
          )))
          || ("maven-failsafe-plugin".equals(mojoExecution.getArtifactId())
          && Boolean.parseBoolean(MavenUtils.getConfigurationValue(
              session,
              mojoExecution,
              "skipITs"
          )))) {
        buildEventsHandler.onTestModuleSkip(
            request,
            moduleName,
            TESTS_SKIPPED_BY_CONFIGURATION_REASON
        );
      }
      buildEventsHandler.onTestModuleFinish(request, moduleName);
    } else {
      buildEventsHandler.onBuildTaskFinish(request, moduleName);
    }
  }

  @Override
  public void mojoFailed(ExecutionEvent event) {
    MojoExecution mojoExecution = event.getMojoExecution();
    MavenSession session = event.getSession();
    MavenExecutionRequest request = session.getRequest();
    MavenProject project = event.getProject();
    String moduleName = MavenUtils.getUniqueModuleName(project, mojoExecution);
    Exception exception = event.getException();

    if (MavenUtils.isTestExecution(mojoExecution)) {
      buildEventsHandler.onTestModuleFail(request, moduleName, exception);
      buildEventsHandler.onTestModuleFinish(request, moduleName);
    } else {
      buildEventsHandler.onBuildTaskFail(request, moduleName, exception);
      buildEventsHandler.onBuildTaskFinish(request, moduleName);
    }
  }
}
