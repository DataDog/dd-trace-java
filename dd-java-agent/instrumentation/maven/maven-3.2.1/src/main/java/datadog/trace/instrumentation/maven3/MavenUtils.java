package datadog.trace.instrumentation.maven3;

import datadog.trace.api.civisibility.domain.JavaAgent;
import datadog.trace.config.inversion.ConfigHelper;
import datadog.trace.util.MethodHandles;
import datadog.trace.util.Strings;
import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import org.apache.maven.BuildFailureException;
import org.apache.maven.cli.CLIManager;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.BuildPluginManager;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.Mojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginManagerException;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.PluginResolutionException;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.apache.maven.toolchain.Toolchain;
import org.apache.maven.toolchain.ToolchainManager;
import org.codehaus.plexus.PlexusContainer;
import org.codehaus.plexus.classworlds.realm.ClassRealm;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluator;
import org.codehaus.plexus.component.configurator.expression.TypeAwareExpressionEvaluator;
import org.codehaus.plexus.component.repository.exception.ComponentLookupException;
import org.codehaus.plexus.configuration.PlexusConfiguration;
import org.codehaus.plexus.configuration.xml.XmlPlexusConfiguration;
import org.codehaus.plexus.logging.Logger;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.slf4j.LoggerFactory;

public abstract class MavenUtils {

  private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(MavenUtils.class);

  private static final String MAVEN_CMD_LINE_ARGS_ENVIRONMENT_VAR = "MAVEN_CMD_LINE_ARGS";

  private static final String MAVEN_VERSION_SYSTEM_PROPERTY = "maven.version";

  private static final String MVN_CMD_LINE_INVOCATION = "mvn";

  private static final String JAVAAGENT_PREFIX = "-javaagent:";

  private static final String JACOCO_AGENT_PACKAGE_PREFIX = "org.jacoco.agent.";

  private static final String SUREFIRE_FORK_NUMBER_PLACEHOLDER = "${surefire.forkNumber}";

  private static final String SUREFIRE_THREAD_NUMBER_PLACEHOLDER = "${surefire.threadNumber}";

  private static final int MAX_FORK_AGENT_CANDIDATES = 64;

  private static final long MAX_JVM_ARG_FILE_BYTES = 1024L * 1024L;

  private static final String MAVEN_SUREFIRE_PLUGIN_KEY =
      "org.apache.maven.plugins:maven-surefire-plugin";

  /**
   * Returns command line used to start the build. Depending on Maven version the actual command
   * line might not be available, in which case we will do our best to recreate one using the state
   * of the request object
   */
  public static String getCommandLine(MavenSession session) {
    String mavenCmdLineArgsEnvVar = ConfigHelper.env(MAVEN_CMD_LINE_ARGS_ENVIRONMENT_VAR);
    if (mavenCmdLineArgsEnvVar != null) {
      return MVN_CMD_LINE_INVOCATION + mavenCmdLineArgsEnvVar;
    }

    Properties sessionSystemProperties = session.getSystemProperties();
    String mavenCmdLineArgsProp =
        sessionSystemProperties.getProperty("env." + MAVEN_CMD_LINE_ARGS_ENVIRONMENT_VAR);
    if (mavenCmdLineArgsProp != null) {
      return MVN_CMD_LINE_INVOCATION + mavenCmdLineArgsProp;
    }

    MavenExecutionRequest request = session.getRequest();
    StringBuilder command = new StringBuilder(MVN_CMD_LINE_INVOCATION);

    if (!request.isInteractiveMode()) {
      command.append(" -").append(CLIManager.BATCH_MODE);
    }

    if (request.getGlobalChecksumPolicy() != null) {
      switch (request.getGlobalChecksumPolicy()) {
        case "fail":
          command.append(" -").append(CLIManager.CHECKSUM_FAILURE_POLICY);
          break;
        case "warn":
          command.append(" -").append(CLIManager.CHECKSUM_WARNING_POLICY);
          break;
        default:
          break;
      }
    }

    if (request.getMakeBehavior() != null) {
      switch (request.getMakeBehavior()) {
        case "make-upstream":
          command.append(" -").append(CLIManager.ALSO_MAKE);
          break;
        case "make-downstream":
          command.append(" -").append(CLIManager.ALSO_MAKE_DEPENDENTS);
          break;
        case "make-both":
          command.append(" -").append(CLIManager.ALSO_MAKE);
          command.append(" -").append(CLIManager.ALSO_MAKE_DEPENDENTS);
          break;
        default:
          break;
      }
    }

    if (request.isShowErrors()) {
      command.append(" -").append(CLIManager.ERRORS);
    }

    if (!Objects.equals(request.getPom().getParent(), request.getBaseDirectory())
        || !Objects.equals(request.getPom().getName(), "pom.xml")) {
      command
          .append(" -")
          .append(CLIManager.ALTERNATE_POM_FILE)
          .append('=')
          .append(request.getPom());
    }

    if (request.getReactorFailureBehavior() != null) {
      switch (request.getReactorFailureBehavior()) {
        case "FAIL_AT_END":
          command.append(" -").append(CLIManager.FAIL_AT_END);
          break;
        case "FAIL_NEVER":
          command.append(" -").append(CLIManager.FAIL_NEVER);
          break;
        default:
          break;
      }
    }

    int loggingLevel = request.getLoggingLevel();
    switch (loggingLevel) {
      case Logger.LEVEL_DEBUG:
        command.append(" -").append(CLIManager.DEBUG);
        break;
      case Logger.LEVEL_ERROR:
        command.append(" -").append(CLIManager.QUIET);
        break;
      default:
        break;
    }

    if (!request.isRecursive()) {
      command.append(" -").append(CLIManager.NON_RECURSIVE);
    }

    if (request.isUpdateSnapshots()) {
      command.append(" -").append(CLIManager.UPDATE_SNAPSHOTS);
    }

    if (request.isNoSnapshotUpdates()) {
      command.append(" -").append(CLIManager.SUPRESS_SNAPSHOT_UPDATES);
    }

    if (request.isOffline()) {
      command.append(" -").append(CLIManager.OFFLINE);
    }

    if (request.getDegreeOfConcurrency() != 1) {
      command.append(" -").append(CLIManager.THREADS).append(request.getDegreeOfConcurrency());
    }

    if (!request.getSelectedProjects().isEmpty()) {
      command.append(" -").append(CLIManager.PROJECT_LIST).append('=');
      Iterator<String> it = request.getSelectedProjects().iterator();
      while (it.hasNext()) {
        command.append(it.next());
        if (it.hasNext()) {
          command.append(',');
        }
      }
    }

    if (request.getResumeFrom() != null && !request.getResumeFrom().isEmpty()) {
      command
          .append(" -")
          .append(CLIManager.RESUME_FROM)
          .append('=')
          .append(request.getResumeFrom());
    }

    List<String> goals = request.getGoals();
    for (String goal : goals) {
      command.append(' ').append(goal);
    }

    if (!request.getActiveProfiles().isEmpty()) {
      command.append(" -").append(CLIManager.ACTIVATE_PROFILES);
      Iterator<String> it = request.getActiveProfiles().iterator();
      while (it.hasNext()) {
        command.append(it.next());
        if (it.hasNext()) {
          command.append(',');
        }
      }
    }

    return command.toString();
  }

  public static String getMavenVersion(MavenSession session) {
    Properties sessionSystemProperties = session.getSystemProperties();
    return sessionSystemProperties.getProperty(MAVEN_VERSION_SYSTEM_PROPERTY);
  }

  public static Throwable getException(MavenExecutionResult result) {
    if (!result.hasExceptions()) {
      return null;
    }
    List<Throwable> exceptions = result.getExceptions();
    if (exceptions.size() == 1) {
      return exceptions.iterator().next();
    } else {
      MavenProject project = result.getProject();
      Throwable t =
          new BuildFailureException(
              "Build failed" + (project != null ? " for " + project.getName() : ""));
      for (Throwable e : exceptions) {
        t.addSuppressed(e);
      }
      return t;
    }
  }

  public static boolean isTestExecution(MojoExecution mojoExecution) {
    Plugin plugin = mojoExecution.getPlugin();
    String artifactId = plugin.getArtifactId();
    String groupId = plugin.getGroupId();
    String goal = mojoExecution.getGoal();
    return "maven-surefire-plugin".equals(artifactId)
            && "org.apache.maven.plugins".equals(groupId)
            && "test".equals(goal)
        || "maven-failsafe-plugin".equals(artifactId)
            && "org.apache.maven.plugins".equals(groupId)
            && "integration-test".equals(goal)
        || "tycho-surefire-plugin".equals(artifactId)
            && "org.eclipse.tycho".equals(groupId)
            && ("test".equals(goal) || "plugin-test".equals(goal) || "bnd-test".equals(goal));
  }

  public static boolean isJacocoInstrumentationExecution(MojoExecution mojoExecution) {
    Plugin plugin = mojoExecution.getPlugin();
    String artifactId = plugin.getArtifactId();
    String groupId = plugin.getGroupId();
    String goal = mojoExecution.getGoal();
    return "jacoco-maven-plugin".equals(artifactId)
        && "org.jacoco".equals(groupId)
        && "prepare-agent".equals(goal);
  }

  public static String getXmlConfigurationValue(Xpp3Dom configuration, String... path) {
    if (configuration == null) {
      return null;
    }

    Xpp3Dom current = getChild(configuration, path, false);
    return current != null ? current.getValue() : null;
  }

  public static Xpp3Dom setXmlConfigurationValue(
      String value, Xpp3Dom configuration, String... path) {
    if (configuration == null) {
      configuration = new Xpp3Dom("configuration");
    }

    Xpp3Dom current = getChild(configuration, path, true);
    current.setValue(value);

    return configuration;
  }

  private static Xpp3Dom getChild(Xpp3Dom parent, String[] path, boolean createIfNeeded) {
    Xpp3Dom current = parent;
    for (String name : path) {
      Xpp3Dom child = current.getChild(name);
      if (child == null) {
        if (createIfNeeded) {
          child = new Xpp3Dom(name);
          current.addChild(child);
        } else {
          return null;
        }
      }
      current = child;
    }
    return current;
  }

  public static String getUniqueModuleName(MavenProject project, MojoExecution mojoExecution) {
    return project.getName()
        + " "
        + mojoExecution.getArtifactId()
        + " "
        + mojoExecution.getExecutionId();
  }

  private static final MethodHandles METHOD_HANDLES =
      new MethodHandles(PlexusContainer.class.getClassLoader());
  private static final MethodHandle SESSION_FIELD =
      METHOD_HANDLES.privateFieldGetter(MavenSession.class, "session");
  private static final MethodHandle LOOKUP_FIELD =
      METHOD_HANDLES.privateFieldGetter("org.apache.maven.internal.impl.AbstractSession", "lookup");
  private static final MethodHandle ALTERNATIVE_LOOKUP_FIELD =
      METHOD_HANDLES.privateFieldGetter("org.apache.maven.internal.impl.DefaultSession", "lookup");
  private static final MethodHandle LOOKUP_METHOD =
      METHOD_HANDLES.method("org.apache.maven.api.services.Lookup", "lookup", Class.class);

  public static PlexusContainer getContainer(MavenSession mavenSession) {
    PlexusContainer container = mavenSession.getContainer();
    if (container != null) {
      return container;
    }
    Object /* org.apache.maven.internal.impl.DefaultSession */ session =
        METHOD_HANDLES.invoke(SESSION_FIELD, mavenSession);
    Object /* org.apache.maven.api.services.Lookup */ lookup;
    if (LOOKUP_FIELD != null) {
      lookup = METHOD_HANDLES.invoke(LOOKUP_FIELD, session);
    } else {
      lookup = METHOD_HANDLES.invoke(ALTERNATIVE_LOOKUP_FIELD, session);
    }
    return METHOD_HANDLES.invoke(LOOKUP_METHOD, lookup, PlexusContainer.class);
  }

  @Nullable
  public static List<Path> getClasspath(MavenSession session, MojoExecution mojoExecution) {
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return null;
    }
    try {
      Mojo mojo = getConfiguredMojo(session, mojoExecution);
      if (mojo == null) {
        return null;
      }

      MojoDescriptor mojoDescriptor = mojoExecution.getMojoDescriptor();
      PluginDescriptor pluginDescriptor = mojoDescriptor.getPluginDescriptor();
      ClassRealm pluginRealm = pluginDescriptor.getClassRealm();
      MethodHandles methodHandles = new MethodHandles(pluginRealm);

      MethodHandle generateTestClasspathMethod =
          findMethod(methodHandles, mojo.getClass(), "generateTestClasspath", true);
      if (generateTestClasspathMethod == null) {
        LOGGER.debug(
            "Could not find generateTestClasspathMethod method in {} class",
            mojo.getClass().getName());
        return null;
      }

      Object /* org.apache.maven.surefire.booter.Classpath */ classPath;

      Object generatedClassPath = methodHandles.invoke(generateTestClasspathMethod, mojo);
      if ("org.apache.maven.surefire.booter.Classpath"
          .equals(generatedClassPath.getClass().getName())) {
        classPath = generatedClassPath;
      } else {
        /* org.apache.maven.plugin.surefire.TestClassPath */
        MethodHandle toClasspathMethod =
            findMethod(methodHandles, generatedClassPath.getClass(), "toClasspath");
        if (toClasspathMethod == null) {
          LOGGER.debug(
              "Could not find toClasspath method in {} class",
              generatedClassPath.getClass().getName());
          return null;
        }
        classPath = methodHandles.invoke(toClasspathMethod, generatedClassPath);
      }

      MethodHandle getClassPathMethod =
          findMethod(methodHandles, classPath.getClass(), "getClassPath");
      if (getClassPathMethod == null) {
        LOGGER.debug(
            "Could not find getClassPath method in {} class", classPath.getClass().getName());
        return null;
      }

      List<String> classpath = methodHandles.invoke(getClassPathMethod, classPath);
      return classpath.stream().map(Paths::get).collect(Collectors.toList());

    } catch (Exception e) {
      LOGGER.debug("Error while getting classpath for mojoExecution {}", mojoExecution, e);
      return null;
    }
  }

  @Nullable
  public static Path getForkedJvmPath(MavenSession session, MojoExecution mojoExecution) {
    if (!MavenUtils.isTestExecution(mojoExecution)) {
      return null;
    }
    try {
      Mojo mojo = getConfiguredMojo(session, mojoExecution);
      String forkedJvm = getEffectiveJvm(mojoExecution, mojo);
      if (forkedJvm == null) {
        forkedJvm = getEffectiveJvmFallback(session, mojoExecution);
      }
      return forkedJvm != null ? Paths.get(forkedJvm) : null;

    } catch (Exception e) {
      LOGGER.debug("Error while getting effective JVM for mojoExecution {}", mojoExecution, e);
      return null;
    }
  }

  private static Mojo getConfiguredMojo(MavenSession session, MojoExecution mojoExecution)
      throws ComponentLookupException, PluginResolutionException, PluginManagerException {
    PlexusContainer container = getContainer(session);

    BuildPluginManager buildPluginManager = container.lookup(BuildPluginManager.class);
    MojoDescriptor mojoDescriptor = mojoExecution.getMojoDescriptor();
    PluginDescriptor pluginDescriptor = mojoDescriptor.getPluginDescriptor();
    // ensure plugin realm is loaded in container
    buildPluginManager.getPluginRealm(session, pluginDescriptor);

    MavenPluginManager mavenPluginManager = container.lookup(MavenPluginManager.class);
    try {
      return mavenPluginManager.getConfiguredMojo(Mojo.class, session, mojoExecution);
    } catch (Exception e) {
      LOGGER.debug("Error while getting effective JVM for mojoExecution {}", mojoExecution, e);
      return null;
    }
  }

  private static String getEffectiveJvm(MojoExecution mojoExecution, Mojo mojo) {
    if (mojo == null) {
      return null;
    }

    MojoDescriptor mojoDescriptor = mojoExecution.getMojoDescriptor();
    PluginDescriptor pluginDescriptor = mojoDescriptor.getPluginDescriptor();
    ClassRealm pluginRealm = pluginDescriptor.getClassRealm();
    MethodHandles methodHandles = new MethodHandles(pluginRealm);

    MethodHandle getEffectiveJvmMethod =
        findMethod(methodHandles, mojo.getClass(), "getEffectiveJvm");
    if (getEffectiveJvmMethod == null) {
      LOGGER.debug("Could not find getEffectiveJvm method in {} class", mojo.getClass().getName());
      return null;
    }
    try {
      // result type differs based on Surefire plugin version
      Object effectiveJvm = methodHandles.invoke(getEffectiveJvmMethod, mojo);

      if (effectiveJvm instanceof String) {
        return (String) effectiveJvm;
      } else if (effectiveJvm instanceof File) {
        return ((File) effectiveJvm).getAbsolutePath();
      }

      Class<?> effectiveJvmClass = effectiveJvm.getClass();
      Method getJvmExecutableMethod = effectiveJvmClass.getMethod("getJvmExecutable");
      Object jvmExecutable = getJvmExecutableMethod.invoke(effectiveJvm);

      if (jvmExecutable instanceof String) {
        return (String) jvmExecutable;
      } else if (jvmExecutable instanceof File) {
        return ((File) jvmExecutable).getAbsolutePath();
      } else if (jvmExecutable == null) {
        LOGGER.debug("Configured JVM executable is null");
        return null;
      } else {
        LOGGER.debug(
            "Unexpected JVM executable type {}, returning null",
            jvmExecutable.getClass().getName());
        return null;
      }

    } catch (Exception e) {
      LOGGER.debug("Error while getting effective JVM for mojo {}", mojo, e);
      return null;
    }
  }

  private static MethodHandle findMethod(
      MethodHandles methodHandles, Class<?> mojoClass, String methodName) {
    return findMethod(methodHandles, mojoClass, methodName, false);
  }

  private static MethodHandle findMethod(
      MethodHandles methodHandles, Class<?> mojoClass, String methodName, boolean acceptVarargs) {
    for (Class<?> clazz = mojoClass; clazz != null; clazz = clazz.getSuperclass()) {
      MethodHandle handle = methodHandles.method(clazz, methodName);
      if (handle != null) {
        return handle;
      }
    }
    if (!acceptVarargs) {
      return null;
    }
    // fallback to a varargs method of the same name, which can also be invoked without arguments:
    // our MethodHandles#invoke delegates to MethodHandle#invokeWithArguments, which collects the
    // missing trailing varargs into an empty array. Necessary for:
    // - AbstractSurefireMojo#generateTestClasspath() in >= 3.6.0-M1: added "ArtifactFilter..."
    // param
    for (Class<?> clazz = mojoClass; clazz != null; clazz = clazz.getSuperclass()) {
      MethodHandle handle =
          methodHandles.method(clazz, m -> m.getName().equals(methodName) && m.isVarArgs());
      if (handle != null) {
        return handle;
      }
    }
    return null;
  }

  /** Fallback method that attempts to recreate the logic used by Maven Surefire plugin */
  static String getEffectiveJvmFallback(MavenSession session, MojoExecution mojoExecution) {
    try {
      String jvm = getConfigurationValue(session, mojoExecution, "jvm");
      if (Strings.isNotBlank(jvm)) {
        return jvm;
      }

      PlexusConfiguration configuration = getConfiguration(mojoExecution);
      PlexusConfiguration jdkToolchain = configuration.getChild("jdkToolchain");
      if (jdkToolchain != null) {
        ExpressionEvaluator expressionEvaluator =
            new PluginParameterExpressionEvaluator(session, mojoExecution);
        Map<String, String> toolchainConfig = new HashMap<>();
        for (PlexusConfiguration child : jdkToolchain.getChildren()) {
          Object value = expressionEvaluator.evaluate(child.getValue());
          if (value != null && Strings.isNotBlank(String.valueOf(value))) {
            toolchainConfig.put(child.getName(), String.valueOf(value));
          }
        }

        if (!toolchainConfig.isEmpty()) {
          PlexusContainer container = MavenUtils.getContainer(session);
          ToolchainManager toolchainManager = container.lookup(ToolchainManager.class);

          MojoDescriptor mojoDescriptor = mojoExecution.getMojoDescriptor();
          PluginDescriptor pluginDescriptor = mojoDescriptor.getPluginDescriptor();
          ClassRealm pluginRealm = pluginDescriptor.getClassRealm();
          MethodHandles methodHandles = new MethodHandles(pluginRealm);
          MethodHandle getToolchains =
              methodHandles.method(
                  ToolchainManager.class,
                  "getToolchains",
                  MavenSession.class,
                  String.class,
                  Map.class);
          List<Toolchain> toolchains =
              methodHandles.invoke(
                  getToolchains, toolchainManager, session, "jdk", toolchainConfig);
          if (toolchains.isEmpty()) {
            LOGGER.debug("Could not find toolchains for {}", toolchainConfig);
            return null;
          }

          Toolchain toolchain = toolchains.iterator().next();
          return toolchain.findTool("java");
        }
      }
      return null;

    } catch (Exception e) {
      LOGGER.debug("Error while getting effective JVM for mojo {}", mojoExecution, e);
      return null;
    }
  }

  static final class AgentLookupContext {
    @Nullable final File baseDir;
    @Nullable final Integer maxActiveFork;

    AgentLookupContext(@Nullable File baseDir, @Nullable Integer maxActiveFork) {
      this.baseDir = baseDir;
      this.maxActiveFork = maxActiveFork;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof AgentLookupContext)) {
        return false;
      }
      AgentLookupContext that = (AgentLookupContext) o;
      return Objects.equals(baseDir, that.baseDir)
          && Objects.equals(maxActiveFork, that.maxActiveFork);
    }

    @Override
    public int hashCode() {
      return Objects.hash(baseDir, maxActiveFork);
    }
  }

  public static JavaAgent getJacocoAgent(
      MavenSession session, MavenProject project, MojoExecution mojoExecution) {
    File workingDir = getWorkingDirectory(session, project, mojoExecution);
    Integer maxActiveFork = getMaxActiveForkNumber(session, mojoExecution);
    JavaAgent jacocoAgent =
        parseJacocoAgent(getArgLine(session, project, mojoExecution), workingDir, maxActiveFork);
    if (jacocoAgent != null) {
      return jacocoAgent;
    }
    Properties projectProperties = project != null ? project.getProperties() : null;
    if (projectProperties != null) {
      String jacocoArgLineProperty =
          MavenProjectConfigurator.getInjectedJacocoArgLineProperty(project);
      return parseJacocoAgent(
          projectProperties.getProperty(jacocoArgLineProperty), workingDir, maxActiveFork);
    }
    return null;
  }

  @Nullable
  static File getWorkingDirectory(
      @Nullable MavenSession session,
      @Nullable MavenProject project,
      @Nullable MojoExecution mojoExecution) {
    File baseDir = project != null ? project.getBasedir() : null;
    if (session == null || mojoExecution == null) {
      return baseDir;
    }
    try {
      PlexusConfiguration pomConfiguration = MavenUtils.getConfiguration(mojoExecution);
      PlexusConfiguration property = pomConfiguration.getChild("workingDirectory");
      if (property == null) {
        return baseDir;
      }
      String rawValue = property.getValue();
      if (Strings.isBlank(rawValue)) {
        rawValue = property.getAttribute("default-value", null);
      }
      if (Strings.isBlank(rawValue)) {
        return baseDir;
      }
      return evaluateWorkingDirectory(session, mojoExecution, baseDir, rawValue);
    } catch (Exception e) {
      LOGGER.debug(
          "Error while trying to resolve workingDirectory config property for mojo {}",
          mojoExecution,
          e);
      return baseDir;
    }
  }

  @Nullable
  private static File evaluateWorkingDirectory(
      MavenSession session,
      MojoExecution mojoExecution,
      @Nullable File baseDir,
      @Nullable String rawValue) {
    if (Strings.isBlank(rawValue)) {
      return baseDir;
    }
    try {
      ExpressionEvaluator expressionEvaluator =
          new PluginParameterExpressionEvaluator(session, mojoExecution);
      Object evaluated = expressionEvaluator.evaluate(rawValue);
      File workingDir;
      if (evaluated instanceof File) {
        workingDir = (File) evaluated;
      } else if (evaluated != null && Strings.isNotBlank(String.valueOf(evaluated))) {
        workingDir = new File(String.valueOf(evaluated).trim());
      } else {
        return baseDir;
      }
      if (!workingDir.isAbsolute()) {
        workingDir = expressionEvaluator.alignToBaseDirectory(workingDir);
        if (!workingDir.isAbsolute() && baseDir != null) {
          workingDir = normalizeFile(new File(baseDir, workingDir.getPath()));
        }
      }
      return workingDir;
    } catch (Exception e) {
      LOGGER.debug("Error while evaluating workingDirectory '{}'", rawValue, e);
      return baseDir;
    }
  }

  /**
   * Returns the upper bound on active Surefire/Failsafe fork numbers (1..N) when the build is
   * serial and the execution's forkCount is known, or {@code null} when fork numbers are unbounded
   * (parallel reactor builds or indeterminate fork configuration).
   */
  @Nullable
  static Integer getMaxActiveForkNumber(
      @Nullable MavenSession session, @Nullable MojoExecution mojoExecution) {
    if (session == null || mojoExecution == null) {
      return null;
    }
    MavenExecutionRequest request = session.getRequest();
    if (request == null || request.getDegreeOfConcurrency() > 1) {
      return null;
    }
    try {
      PlexusConfiguration pomConfiguration = MavenUtils.getConfiguration(mojoExecution);
      ExpressionEvaluator expressionEvaluator =
          new PluginParameterExpressionEvaluator(session, mojoExecution);
      // Surefire 2.x converts deprecated forkMode before reading forkCount (e.g. forkMode=perthread
      // overrides forkCount=1 with threadCount/perCoreThreadCount), so check forkMode first.
      PlexusConfiguration forkModeProp = pomConfiguration.getChild("forkMode");
      String forkMode = evaluateOptionalString(expressionEvaluator, forkModeProp, true);
      if (forkMode == null) {
        forkMode = evaluateExpressionString(expressionEvaluator, "${forkMode}");
      }
      if (isLegacyUnboundedForkMode(forkMode)) {
        return null;
      }
      PlexusConfiguration forkCountProp = pomConfiguration.getChild("forkCount");
      String forkCount = evaluateOptionalString(expressionEvaluator, forkCountProp, true);
      if (forkCount != null) {
        return parseForkCount(forkCount);
      }
      return 1;
    } catch (Exception e) {
      LOGGER.debug(
          "Error while trying to resolve forkCount config property for mojo {}", mojoExecution, e);
      return null;
    }
  }

  private static boolean isLegacyUnboundedForkMode(@Nullable String forkMode) {
    if (Strings.isBlank(forkMode)) {
      return false;
    }
    String normalizedMode = forkMode.trim().toLowerCase(Locale.ROOT);
    return "perthread".equals(normalizedMode) || "never".equals(normalizedMode);
  }

  @Nullable
  private static String evaluateExpressionString(
      ExpressionEvaluator expressionEvaluator, String expression)
      throws ExpressionEvaluationException {
    Object evaluated = expressionEvaluator.evaluate(expression);
    if (evaluated != null && Strings.isNotBlank(String.valueOf(evaluated))) {
      String value = String.valueOf(evaluated).trim();
      if (expression.startsWith("${") && expression.endsWith("}") && expression.equals(value)) {
        return null;
      }
      return value;
    }
    return null;
  }

  @Nullable
  private static String evaluateOptionalString(
      ExpressionEvaluator expressionEvaluator,
      @Nullable PlexusConfiguration property,
      boolean includeDefault)
      throws ExpressionEvaluationException {
    if (property == null) {
      return null;
    }
    String rawValue = property.getValue();
    if (Strings.isNotBlank(rawValue)) {
      Object evaluated = expressionEvaluator.evaluate(rawValue);
      if (evaluated != null && Strings.isNotBlank(String.valueOf(evaluated))) {
        return String.valueOf(evaluated).trim();
      }
    }
    if (includeDefault) {
      String defaultValue = property.getAttribute("default-value", null);
      if (Strings.isNotBlank(defaultValue)) {
        Object evaluated = expressionEvaluator.evaluate(defaultValue);
        if (evaluated != null && Strings.isNotBlank(String.valueOf(evaluated))) {
          return String.valueOf(evaluated).trim();
        }
      }
    }
    return null;
  }

  @Nullable
  private static Integer parseForkCount(@Nullable String rawForkCount) {
    if (Strings.isBlank(rawForkCount)) {
      return null;
    }
    String trimmed = rawForkCount.trim();
    try {
      char lastChar = trimmed.charAt(trimmed.length() - 1);
      if (lastChar == 'C' || lastChar == 'c') {
        double factor = Double.parseDouble(trimmed.substring(0, trimmed.length() - 1).trim());
        if (Double.isNaN(factor) || Double.isInfinite(factor) || factor <= 0.0) {
          return null;
        }
        int computed = (int) Math.ceil(factor * Runtime.getRuntime().availableProcessors());
        return Math.max(1, computed);
      }
      int parsed = Integer.parseInt(trimmed);
      return parsed > 0 ? parsed : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static File normalizeFile(File file) {
    try {
      return file.toPath().normalize().toFile();
    } catch (InvalidPathException e) {
      return file;
    }
  }

  private static boolean containsForkPlaceholder(String value) {
    return value.contains(SUREFIRE_FORK_NUMBER_PLACEHOLDER)
        || value.contains(SUREFIRE_THREAD_NUMBER_PLACEHOLDER);
  }

  private static String replaceForkPlaceholders(String value, String forkNumber) {
    return value
        .replace(SUREFIRE_THREAD_NUMBER_PLACEHOLDER, forkNumber)
        .replace(SUREFIRE_FORK_NUMBER_PLACEHOLDER, forkNumber);
  }

  @Nullable
  static JavaAgent parseJacocoAgent(@Nullable String resolvedArgLineValue) {
    return parseJacocoAgent(resolvedArgLineValue, null, null);
  }

  @Nullable
  static JavaAgent parseJacocoAgent(@Nullable String resolvedArgLineValue, @Nullable File baseDir) {
    return parseJacocoAgent(resolvedArgLineValue, baseDir, null);
  }

  @Nullable
  static JavaAgent parseJacocoAgent(
      @Nullable String resolvedArgLineValue,
      @Nullable File baseDir,
      @Nullable Integer maxActiveFork) {
    String rawArg = extractJacocoAgentArg(resolvedArgLineValue, baseDir, maxActiveFork);
    if (rawArg == null) {
      return null;
    }
    String unquoted = unquoteArgToken(rawArg);
    int agentArgsBegin = unquoted.indexOf('=');
    if (agentArgsBegin < 0) {
      return new JavaAgent(unquoted.substring(JAVAAGENT_PREFIX.length()), null);
    }
    String path = unquoted.substring(JAVAAGENT_PREFIX.length(), agentArgsBegin);
    String agentArgs = unquoted.substring(agentArgsBegin + 1);
    return new JavaAgent(path, agentArgs);
  }

  @Nullable
  static String extractJacocoAgentArg(@Nullable String resolvedArgLineValue) {
    return extractJacocoAgentArg(resolvedArgLineValue, null, null);
  }

  @Nullable
  static String extractJacocoAgentArg(
      @Nullable String resolvedArgLineValue, @Nullable File baseDir) {
    return extractJacocoAgentArg(resolvedArgLineValue, baseDir, null);
  }

  @Nullable
  static String extractJacocoAgentArg(
      @Nullable String resolvedArgLineValue,
      @Nullable File baseDir,
      @Nullable Integer maxActiveFork) {
    return extractJacocoAgentArg(
        resolvedArgLineValue,
        Collections.singletonList(new AgentLookupContext(baseDir, maxActiveFork)));
  }

  @Nullable
  private static String extractJacocoAgentArg(
      @Nullable String resolvedArgLineValue, List<AgentLookupContext> lookupContexts) {
    if (resolvedArgLineValue == null) {
      return null;
    }
    int len = resolvedArgLineValue.length();
    int i = 0;
    while (i < len) {
      while (i < len && Character.isWhitespace(resolvedArgLineValue.charAt(i))) {
        i++;
      }
      if (i >= len) {
        break;
      }
      int start = i;
      i = scanArgTokenEnd(resolvedArgLineValue, start);
      String rawToken = resolvedArgLineValue.substring(start, i);
      String unquoted = unquoteArgToken(rawToken);
      if (isJacocoJavaAgentArg(unquoted, lookupContexts)) {
        return rawToken;
      }
      if (isJvmArgFileToken(unquoted)) {
        List<File> argFiles = resolveArgFiles(unquoted.substring(1), lookupContexts);
        for (File argFile : argFiles) {
          List<String> argFileArgs = parseJvmArgFile(argFile);
          if (argFileArgs != null) {
            for (String arg : argFileArgs) {
              if (isJacocoJavaAgentArg(arg, lookupContexts)) {
                return formatArgLineToken(arg);
              }
            }
          }
        }
      }
    }
    return null;
  }

  static String removeJacocoAgentArgs(@Nullable String argLine, @Nullable File baseDir) {
    return removeJacocoAgentArgs(
        argLine, Collections.singletonList(new AgentLookupContext(baseDir, null)));
  }

  static String removeJacocoAgentArgs(
      @Nullable String argLine, List<AgentLookupContext> lookupContexts) {
    if (argLine == null) {
      return "";
    }
    StringBuilder result = new StringBuilder();
    int len = argLine.length();
    int i = 0;
    while (i < len) {
      while (i < len && Character.isWhitespace(argLine.charAt(i))) {
        i++;
      }
      if (i >= len) {
        break;
      }
      int start = i;
      i = scanArgTokenEnd(argLine, start);
      String rawToken = argLine.substring(start, i);
      String unquoted = unquoteArgToken(rawToken);
      if (isJacocoJavaAgentArg(unquoted, lookupContexts)) {
        continue;
      }
      if (isJvmArgFileToken(unquoted)) {
        List<String> filteredFromArgFile =
            filterJvmArgFileIfContainsJacoco(unquoted.substring(1), lookupContexts);
        if (filteredFromArgFile != null) {
          if (!filteredFromArgFile.isEmpty()) {
            Path filteredFile = writeFilteredJvmArgFile(filteredFromArgFile);
            if (filteredFile != null) {
              appendArgToken(result, formatArgLineToken("@" + filteredFile.toAbsolutePath()));
            } else {
              appendArgToken(result, rawToken);
            }
          }
          continue;
        }
      }
      appendArgToken(result, rawToken);
    }
    return result.toString();
  }

  private static void appendArgToken(StringBuilder result, String token) {
    if (result.length() > 0) {
      result.append(' ');
    }
    result.append(token);
  }

  private static boolean isJvmArgFileToken(String unquotedToken) {
    return unquotedToken.length() > 1
        && unquotedToken.charAt(0) == '@'
        && unquotedToken.charAt(1) != '@';
  }

  @Nullable
  private static List<String> filterJvmArgFileIfContainsJacoco(
      String argFilePath, List<AgentLookupContext> lookupContexts) {
    List<File> argFiles = resolveArgFiles(argFilePath, lookupContexts);
    for (File argFile : argFiles) {
      List<String> argFileArgs = parseJvmArgFile(argFile);
      if (argFileArgs == null) {
        continue;
      }
      boolean foundJacoco = false;
      List<String> remaining = new ArrayList<>(argFileArgs.size());
      for (String arg : argFileArgs) {
        if (isJacocoJavaAgentArg(arg, lookupContexts)) {
          foundJacoco = true;
        } else {
          remaining.add(arg);
        }
      }
      if (foundJacoco) {
        return remaining;
      }
    }
    return null;
  }

  @Nullable
  private static Path writeFilteredJvmArgFile(List<String> retainedArgs) {
    try {
      // Keep retained @argfile options (which may contain credentials) in an owner-only temp file
      // instead of inlining them onto the forked command line / Surefire debug logs.
      Path tempFile = Files.createTempFile("dd-jacoco-filtered-", ".args");
      tempFile.toFile().deleteOnExit();
      StringBuilder content = new StringBuilder();
      for (String arg : retainedArgs) {
        content.append(formatJvmArgFileToken(arg)).append('\n');
      }
      Files.write(tempFile, content.toString().getBytes(StandardCharsets.UTF_8));
      return tempFile;
    } catch (IOException e) {
      LOGGER.warn("Could not write filtered JVM argument file", e);
      return null;
    }
  }

  private static String formatJvmArgFileToken(String arg) {
    if (arg.isEmpty()) {
      return "\"\"";
    }
    boolean needsQuoting = false;
    for (int i = 0; i < arg.length(); i++) {
      char c = arg.charAt(i);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '#' || c == '"'
          || c == '\'' || c == '\\') {
        needsQuoting = true;
        break;
      }
    }
    if (!needsQuoting) {
      return arg;
    }
    StringBuilder out = new StringBuilder(arg.length() + 4);
    out.append('"');
    for (int i = 0; i < arg.length(); i++) {
      char c = arg.charAt(i);
      switch (c) {
        case '\\':
          out.append("\\\\");
          break;
        case '"':
          out.append("\\\"");
          break;
        case '\n':
          out.append("\\n");
          break;
        case '\r':
          out.append("\\r");
          break;
        case '\t':
          out.append("\\t");
          break;
        case '\f':
          out.append("\\f");
          break;
        default:
          out.append(c);
          break;
      }
    }
    out.append('"');
    return out.toString();
  }

  private static List<File> resolveArgFiles(
      String argFilePath, List<AgentLookupContext> lookupContexts) {
    for (AgentLookupContext context : lookupContexts) {
      List<File> files = resolveCandidateFiles(argFilePath, context.baseDir, context.maxActiveFork);
      if (!files.isEmpty()) {
        return files;
      }
    }
    return Collections.emptyList();
  }

  @Nullable
  static List<String> parseJvmArgFile(File file) {
    try {
      Path path = file.toPath();
      if (!Files.isRegularFile(path) || Files.size(path) > MAX_JVM_ARG_FILE_BYTES) {
        return null;
      }
      String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
      return parseJvmArgFileContent(content);
    } catch (IOException | InvalidPathException e) {
      LOGGER.debug("Could not read JVM argument file {}", file, e);
      return null;
    }
  }

  private static List<String> parseJvmArgFileContent(String content) {
    List<String> args = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean inToken = false;
    char quote = 0;
    int len = content.length();
    for (int i = 0; i < len; i++) {
      char c = content.charAt(i);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        } else if (c == '\\' && i + 1 < len) {
          char next = content.charAt(++i);
          switch (next) {
            case 'n':
              current.append('\n');
              break;
            case 'r':
              current.append('\r');
              break;
            case 't':
              current.append('\t');
              break;
            case 'f':
              current.append('\f');
              break;
            case '\r':
              if (i + 1 < len && content.charAt(i + 1) == '\n') {
                i++;
              }
              while (i + 1 < len
                  && (content.charAt(i + 1) == ' ' || content.charAt(i + 1) == '\t')) {
                i++;
              }
              break;
            case '\n':
              while (i + 1 < len
                  && (content.charAt(i + 1) == ' ' || content.charAt(i + 1) == '\t')) {
                i++;
              }
              break;
            default:
              current.append(next);
              break;
          }
        } else {
          current.append(c);
        }
      } else if (c == '#') {
        // OpenJDK args.c discards an unfinished unquoted token when an inline '#' starts a comment.
        if (inToken) {
          current.setLength(0);
          inToken = false;
        }
        while (i + 1 < len && content.charAt(i + 1) != '\n' && content.charAt(i + 1) != '\r') {
          i++;
        }
      } else if (c == '"' || c == '\'') {
        quote = c;
        inToken = true;
      } else if (Character.isWhitespace(c)) {
        if (inToken) {
          args.add(current.toString());
          current.setLength(0);
          inToken = false;
        }
      } else {
        current.append(c);
        inToken = true;
      }
    }
    if (inToken) {
      args.add(current.toString());
    }
    return args;
  }

  private static String formatArgLineToken(String value) {
    if (value.isEmpty()) {
      return "\"\"";
    }
    boolean needsQuoting = false;
    boolean hasDoubleQuote = false;
    boolean hasSingleQuote = false;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isWhitespace(c)) {
        needsQuoting = true;
      } else if (c == '"') {
        needsQuoting = true;
        hasDoubleQuote = true;
      } else if (c == '\'') {
        needsQuoting = true;
        hasSingleQuote = true;
      }
    }
    if (!needsQuoting) {
      return value;
    }
    if (!hasDoubleQuote) {
      return "\"" + value + "\"";
    }
    if (!hasSingleQuote) {
      return "'" + value + "'";
    }
    StringBuilder out = new StringBuilder(value.length() + 8);
    int i = 0;
    while (i < value.length()) {
      if (value.charAt(i) == '"') {
        out.append("'\"'");
        i++;
      } else {
        out.append('"');
        while (i < value.length() && value.charAt(i) != '"') {
          out.append(value.charAt(i));
          i++;
        }
        out.append('"');
      }
    }
    return out.toString();
  }

  private static int scanArgTokenEnd(String argLine, int start) {
    int len = argLine.length();
    int i = start;
    char quote = 0;
    while (i < len) {
      char c = argLine.charAt(i);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        } else if (c == '\\' && quote == '"' && i + 1 < len && argLine.charAt(i + 1) == '"') {
          i++;
        }
      } else if (c == '"' || c == '\'') {
        quote = c;
      } else if (Character.isWhitespace(c)) {
        break;
      }
      i++;
    }
    return i;
  }

  private static String unquoteArgToken(String token) {
    int len = token.length();
    StringBuilder out = null;
    char quote = 0;
    for (int i = 0; i < len; i++) {
      char c = token.charAt(i);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
          continue;
        }
        if (c == '\\' && quote == '"' && i + 1 < len && token.charAt(i + 1) == '"') {
          if (out == null) {
            out = new StringBuilder(len);
            out.append(token, 0, i);
          }
          out.append('"');
          i++;
          continue;
        }
      } else if (c == '"' || c == '\'') {
        if (out == null) {
          out = new StringBuilder(len);
          out.append(token, 0, i);
        }
        quote = c;
        continue;
      }
      if (out != null) {
        out.append(c);
      }
    }
    return out != null ? out.toString() : token;
  }

  private static boolean isJacocoJavaAgentArg(String arg, List<AgentLookupContext> lookupContexts) {
    if (!arg.startsWith(JAVAAGENT_PREFIX)) {
      return false;
    }
    int agentArgsBegin = arg.indexOf('=');
    String path =
        agentArgsBegin < 0
            ? arg.substring(JAVAAGENT_PREFIX.length())
            : arg.substring(JAVAAGENT_PREFIX.length(), agentArgsBegin);
    if (Strings.isBlank(path)) {
      return false;
    }
    boolean sawNonJacoco = false;
    boolean sawUnreadable = false;
    for (int ctxIdx = 0; ctxIdx < lookupContexts.size(); ctxIdx++) {
      AgentLookupContext context = lookupContexts.get(ctxIdx);
      List<File> jarFiles = resolveCandidateFiles(path, context.baseDir, context.maxActiveFork);
      boolean ctxSawNonJacoco = false;
      boolean ctxSawUnreadable = false;
      for (File jarFile : jarFiles) {
        if (jarFile.isFile()) {
          Boolean verifiedByManifest = isJacocoAgentJar(jarFile);
          if (Boolean.TRUE.equals(verifiedByManifest)) {
            return true;
          }
          if (Boolean.FALSE.equals(verifiedByManifest)) {
            ctxSawNonJacoco = true;
            sawNonJacoco = true;
          } else {
            ctxSawUnreadable = true;
            sawUnreadable = true;
          }
        }
      }
      if (ctxIdx == 0 && ctxSawNonJacoco && !ctxSawUnreadable) {
        // The active fork's own working directory resolved the agent path to verified non-JaCoCo
        // JAR(s), so this fork will not load JaCoCo from it.
        return false;
      }
    }
    if (sawNonJacoco && !sawUnreadable) {
      return false;
    }
    int lastSeparator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
    String fileName = lastSeparator >= 0 ? path.substring(lastSeparator + 1) : path;
    return fileName.toLowerCase(Locale.ROOT).contains("jacoco");
  }

  private static List<File> resolveCandidateFiles(
      String path, @Nullable File baseDir, @Nullable Integer maxActiveFork) {
    File rawFile = new File(path);
    boolean isRelative = !rawFile.isAbsolute();
    // Do not lexically normalize agent paths so symlink/.. resolution matches the JVM on POSIX.
    File directFile = isRelative && baseDir != null ? new File(baseDir, path) : rawFile;
    if (directFile.isFile()) {
      return Collections.singletonList(directFile);
    }

    boolean hasForkPlaceholder =
        containsForkPlaceholder(path)
            || (isRelative && baseDir != null && containsForkPlaceholder(baseDir.getPath()));
    if (!hasForkPlaceholder) {
      if (isRelative && baseDir != null) {
        File peeled = peelUncreatedBaseDir(baseDir, path);
        if (peeled != null && peeled.isFile()) {
          return Collections.singletonList(peeled);
        }
      }
      return Collections.emptyList();
    }

    // Surefire draws fork numbers dynamically at fork time (and may assign fork > 1 in parallel
    // reactor builds even with forkCount=1). In serial builds we restrict matches to 1..forkCount
    // so stale inactive fork directories never suppress coverage injection.
    List<File> matches = new ArrayList<>();
    collectForkTemplateFiles(directFile, maxActiveFork, matches);
    if (isRelative && baseDir != null) {
      File peeled = peelUncreatedBaseDir(baseDir, path);
      if (peeled != null) {
        if (!containsForkPlaceholder(peeled.getPath())) {
          if (peeled.isFile() && !matches.contains(peeled)) {
            matches.add(peeled);
          }
        } else if (matches.isEmpty()) {
          collectForkTemplateFiles(peeled, maxActiveFork, matches);
        }
      }
    }
    return matches;
  }

  private static void collectForkTemplateFiles(
      File templateFile, @Nullable Integer maxActiveFork, List<File> matches) {
    List<String> segments = new ArrayList<>();
    File root = extractRootAndSegments(templateFile, segments);
    if (root == null) {
      return;
    }
    collectForkTemplateFiles(root, segments, 0, null, maxActiveFork, matches);
  }

  @Nullable
  private static File extractRootAndSegments(File file, List<String> segmentsOut) {
    Deque<String> stack = new ArrayDeque<>();
    File current = file;
    while (current != null && current.getParentFile() != null) {
      stack.addFirst(current.getName());
      current = current.getParentFile();
    }
    if (current == null) {
      return null;
    }
    if (!current.isAbsolute()) {
      stack.addFirst(current.getName());
      segmentsOut.addAll(stack);
      return new File(".");
    }
    segmentsOut.addAll(stack);
    return current;
  }

  private static void collectForkTemplateFiles(
      File currentDir,
      List<String> segments,
      int index,
      @Nullable String boundForkNumber,
      @Nullable Integer maxActiveFork,
      List<File> matches) {
    if (matches.size() >= MAX_FORK_AGENT_CANDIDATES) {
      return;
    }
    if (index == segments.size()) {
      if (currentDir.isFile()) {
        matches.add(currentDir);
      }
      return;
    }
    String segment = segments.get(index);
    if (!containsForkPlaceholder(segment)) {
      collectForkTemplateFiles(
          new File(currentDir, segment),
          segments,
          index + 1,
          boundForkNumber,
          maxActiveFork,
          matches);
      return;
    }
    if (boundForkNumber != null) {
      String substituted = replaceForkPlaceholders(segment, boundForkNumber);
      collectForkTemplateFiles(
          new File(currentDir, substituted),
          segments,
          index + 1,
          boundForkNumber,
          maxActiveFork,
          matches);
      return;
    }
    File[] children = currentDir.listFiles();
    if (children == null || children.length == 0) {
      return;
    }
    Arrays.sort(children, Comparator.comparing(File::getName));
    Pattern pattern = compileForkSegmentPattern(segment);
    for (File child : children) {
      if (matches.size() >= MAX_FORK_AGENT_CANDIDATES) {
        return;
      }
      Matcher matcher = pattern.matcher(child.getName());
      if (matcher.matches()) {
        String forkNumber = matcher.group(1);
        if (maxActiveFork != null) {
          int parsedForkNumber = parsePositiveInt(forkNumber);
          if (parsedForkNumber < 1 || parsedForkNumber > maxActiveFork) {
            continue;
          }
        }
        collectForkTemplateFiles(
            new File(currentDir, child.getName()),
            segments,
            index + 1,
            forkNumber,
            maxActiveFork,
            matches);
      }
    }
  }

  private static int parsePositiveInt(String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static Pattern compileForkSegmentPattern(String segment) {
    StringBuilder regex = new StringBuilder("^");
    int pos = 0;
    boolean hasCaptureGroup = false;
    while (pos < segment.length()) {
      int forkIdx = segment.indexOf(SUREFIRE_FORK_NUMBER_PLACEHOLDER, pos);
      int threadIdx = segment.indexOf(SUREFIRE_THREAD_NUMBER_PLACEHOLDER, pos);
      int nextIdx;
      int placeholderLen;
      if (forkIdx >= 0 && (threadIdx < 0 || forkIdx < threadIdx)) {
        nextIdx = forkIdx;
        placeholderLen = SUREFIRE_FORK_NUMBER_PLACEHOLDER.length();
      } else if (threadIdx >= 0) {
        nextIdx = threadIdx;
        placeholderLen = SUREFIRE_THREAD_NUMBER_PLACEHOLDER.length();
      } else {
        regex.append(Pattern.quote(segment.substring(pos)));
        break;
      }
      if (nextIdx > pos) {
        regex.append(Pattern.quote(segment.substring(pos, nextIdx)));
      }
      regex.append(hasCaptureGroup ? "\\1" : "([1-9][0-9]*)");
      hasCaptureGroup = true;
      pos = nextIdx + placeholderLen;
    }
    regex.append('$');
    return Pattern.compile(regex.toString());
  }

  @Nullable
  private static File peelUncreatedBaseDir(File baseDir, String relativePath) {
    File currentBase = baseDir;
    String remaining = relativePath;
    boolean peeledAny = false;
    while (currentBase != null) {
      while (remaining.startsWith("./") || remaining.startsWith(".\\")) {
        remaining = remaining.substring(2);
      }
      if (remaining.startsWith("../") || remaining.startsWith("..\\")) {
        if (!isDefinitelyNonExistent(currentBase)) {
          break;
        }
        File parent = currentBase.getParentFile();
        if (parent == null) {
          break;
        }
        currentBase = parent;
        remaining = remaining.substring(3);
        peeledAny = true;
      } else {
        break;
      }
    }
    if (!peeledAny || remaining.isEmpty()) {
      return null;
    }
    return new File(currentBase, remaining);
  }

  private static boolean isDefinitelyNonExistent(File file) {
    try {
      return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    } catch (InvalidPathException e) {
      return false;
    }
  }

  @Nullable
  private static Boolean isJacocoAgentJar(File jarFile) {
    try (JarFile jar = new JarFile(jarFile)) {
      Manifest manifest = jar.getManifest();
      if (manifest == null) {
        return Boolean.FALSE;
      }
      String premainClass = manifest.getMainAttributes().getValue("Premain-Class");
      if (premainClass != null) {
        return premainClass.trim().startsWith(JACOCO_AGENT_PACKAGE_PREFIX);
      }
      return Boolean.FALSE;
    } catch (IOException e) {
      LOGGER.debug("Could not inspect Java agent jar {}", jarFile, e);
      return null;
    }
  }

  @Nullable
  public static String getArgLine(
      MavenSession session, MavenProject project, MojoExecution mojoExecution) {
    try {
      String resolvedArgLineValue = getConfigurationValue(session, mojoExecution, "argLine");
      if (resolvedArgLineValue == null) {
        return null;
      }

      // The @{propName} syntax is specific to Surefire/Failsafe plugins
      // so standard expression evaluators won't handle the resolution.
      Properties projectProperties = project.getModel().getProperties();
      String sharedCliPropertyName =
          MavenProjectConfigurator.getSharedJacocoCliPropertyName(project);
      String sharedCliPropertyValue =
          MavenProjectConfigurator.getSharedJacocoCliPropertyValue(project);
      AgentLookupContext currentContext = null;
      for (String key : projectProperties.stringPropertyNames()) {
        String field = "@{" + key + "}";
        if (resolvedArgLineValue.contains(field)) {
          String value = projectProperties.getProperty(key, "");
          if (key.equals(sharedCliPropertyName) && sharedCliPropertyValue != null) {
            if (currentContext == null) {
              currentContext =
                  new AgentLookupContext(
                      getWorkingDirectory(session, project, mojoExecution),
                      getMaxActiveForkNumber(session, mojoExecution));
            }
            if (value.isEmpty()) {
              MavenProjectConfigurator.recordSharedJacocoCliLookupContext(
                  project, currentContext.baseDir, currentContext.maxActiveFork);
              value = sharedCliPropertyValue;
            } else {
              String cliContribution;
              if (extractJacocoAgentArg(value, Collections.singletonList(currentContext)) != null) {
                List<AgentLookupContext> cliContexts =
                    buildSharedCliLookupContexts(session, project, mojoExecution, currentContext);
                cliContribution = removeJacocoAgentArgs(sharedCliPropertyValue, cliContexts);
              } else {
                cliContribution = sharedCliPropertyValue;
              }
              if (Strings.isNotBlank(cliContribution)) {
                value = value + " " + cliContribution;
              }
            }
          }
          resolvedArgLineValue = resolvedArgLineValue.replace(field, value);
        }
      }
      return resolvedArgLineValue;

    } catch (Exception e) {
      LOGGER.warn("Error while trying to resolve arg line for mojo {}", mojoExecution, e);
      return null;
    }
  }

  private static List<AgentLookupContext> buildSharedCliLookupContexts(
      @Nullable MavenSession session,
      MavenProject project,
      @Nullable MojoExecution mojoExecution,
      AgentLookupContext currentContext) {
    List<AgentLookupContext> contexts = new ArrayList<>();
    contexts.add(currentContext);
    for (AgentLookupContext recorded :
        MavenProjectConfigurator.getSharedJacocoCliLookupContexts(project)) {
      if (!contexts.contains(recorded)) {
        contexts.add(recorded);
      }
    }
    addConfiguredPluginLookupContexts(
        session, project, mojoExecution, project.getPlugin(MAVEN_SUREFIRE_PLUGIN_KEY), contexts);
    if (project.getPluginManagement() != null) {
      addConfiguredPluginLookupContexts(
          session,
          project,
          mojoExecution,
          project.getPluginManagement().getPluginsAsMap().get(MAVEN_SUREFIRE_PLUGIN_KEY),
          contexts);
    }
    File baseDir = project.getBasedir();
    if (baseDir != null) {
      boolean hasBaseDir = false;
      for (AgentLookupContext existing : contexts) {
        if (Objects.equals(baseDir, existing.baseDir)) {
          hasBaseDir = true;
          break;
        }
      }
      if (!hasBaseDir) {
        contexts.add(
            new AgentLookupContext(baseDir, getDefaultSerialMaxActiveFork(session, project)));
      }
    }
    return contexts;
  }

  private static void addConfiguredPluginLookupContexts(
      @Nullable MavenSession session,
      MavenProject project,
      @Nullable MojoExecution mojoExecution,
      @Nullable Plugin plugin,
      List<AgentLookupContext> contexts) {
    if (plugin == null || session == null || mojoExecution == null) {
      return;
    }
    File baseDir = project.getBasedir();
    Xpp3Dom pluginConfig =
        plugin.getConfiguration() instanceof Xpp3Dom ? (Xpp3Dom) plugin.getConfiguration() : null;
    String pluginWorkingDir = getXmlConfigurationValue(pluginConfig, "workingDirectory");
    String pluginForkCount = getXmlConfigurationValue(pluginConfig, "forkCount");
    String pluginForkMode = getXmlConfigurationValue(pluginConfig, "forkMode");
    if (Strings.isNotBlank(pluginWorkingDir)
        || Strings.isNotBlank(pluginForkCount)
        || Strings.isNotBlank(pluginForkMode)) {
      addEvaluatedPluginLookupContext(
          session,
          mojoExecution,
          baseDir,
          pluginWorkingDir,
          pluginForkCount,
          pluginForkMode,
          contexts);
    }
    for (PluginExecution execution : plugin.getExecutions()) {
      Xpp3Dom execConfig =
          execution.getConfiguration() instanceof Xpp3Dom
              ? (Xpp3Dom) execution.getConfiguration()
              : null;
      String execWorkingDir = getXmlConfigurationValue(execConfig, "workingDirectory");
      if (Strings.isBlank(execWorkingDir)) {
        execWorkingDir = pluginWorkingDir;
      }
      String execForkCount = getXmlConfigurationValue(execConfig, "forkCount");
      if (Strings.isBlank(execForkCount)) {
        execForkCount = pluginForkCount;
      }
      String execForkMode = getXmlConfigurationValue(execConfig, "forkMode");
      if (Strings.isBlank(execForkMode)) {
        execForkMode = pluginForkMode;
      }
      if (Strings.isNotBlank(execWorkingDir)
          || Strings.isNotBlank(execForkCount)
          || Strings.isNotBlank(execForkMode)) {
        addEvaluatedPluginLookupContext(
            session, mojoExecution, baseDir, execWorkingDir, execForkCount, execForkMode, contexts);
      }
    }
  }

  private static void addEvaluatedPluginLookupContext(
      MavenSession session,
      MojoExecution mojoExecution,
      @Nullable File baseDir,
      @Nullable String rawWorkingDir,
      @Nullable String rawForkCount,
      @Nullable String rawForkMode,
      List<AgentLookupContext> contexts) {
    File workingDir = evaluateWorkingDirectory(session, mojoExecution, baseDir, rawWorkingDir);
    Integer maxActiveFork =
        resolveConfiguredMaxActiveFork(session, mojoExecution, rawForkCount, rawForkMode);
    AgentLookupContext context = new AgentLookupContext(workingDir, maxActiveFork);
    if (!contexts.contains(context)) {
      contexts.add(context);
    }
  }

  @Nullable
  static Integer resolveConfiguredMaxActiveFork(
      MavenSession session,
      MojoExecution mojoExecution,
      @Nullable String rawForkCount,
      @Nullable String rawForkMode) {
    MavenExecutionRequest request = session.getRequest();
    if (request == null || request.getDegreeOfConcurrency() > 1) {
      return null;
    }
    try {
      ExpressionEvaluator expressionEvaluator =
          new PluginParameterExpressionEvaluator(session, mojoExecution);
      String forkMode =
          Strings.isNotBlank(rawForkMode)
              ? evaluateExpressionString(expressionEvaluator, rawForkMode)
              : null;
      if (forkMode == null) {
        forkMode = evaluateExpressionString(expressionEvaluator, "${forkMode}");
      }
      if (isLegacyUnboundedForkMode(forkMode)) {
        return null;
      }
      if (Strings.isNotBlank(rawForkCount)) {
        String evaluated = evaluateExpressionString(expressionEvaluator, rawForkCount);
        if (evaluated != null) {
          return parseForkCount(evaluated);
        }
      }
      String cliForkCount = evaluateExpressionString(expressionEvaluator, "${forkCount}");
      if (cliForkCount != null) {
        return parseForkCount(cliForkCount);
      }
      return 1;
    } catch (Exception e) {
      LOGGER.debug("Error while resolving configured forkCount", e);
      return null;
    }
  }

  @Nullable
  private static Integer getDefaultSerialMaxActiveFork(
      @Nullable MavenSession session, @Nullable MavenProject project) {
    if (session == null || session.getRequest() == null) {
      return null;
    }
    if (session.getRequest().getDegreeOfConcurrency() > 1) {
      return null;
    }
    String forkMode = getSessionOrProjectProperty(session, project, "forkMode");
    if (isLegacyUnboundedForkMode(forkMode)) {
      return null;
    }
    String forkCount = getSessionOrProjectProperty(session, project, "forkCount");
    if (forkCount != null) {
      return parseForkCount(forkCount);
    }
    return 1;
  }

  @Nullable
  private static String getSessionOrProjectProperty(
      MavenSession session, @Nullable MavenProject project, String key) {
    Properties userProps = session.getUserProperties();
    String value = userProps != null ? userProps.getProperty(key) : null;
    if (Strings.isBlank(value)) {
      Properties sysProps = session.getSystemProperties();
      value = sysProps != null ? sysProps.getProperty(key) : null;
    }
    if (Strings.isBlank(value) && project != null && project.getProperties() != null) {
      value = project.getProperties().getProperty(key);
    }
    return Strings.isNotBlank(value) ? value.trim() : null;
  }

  @Nullable
  public static String getConfigurationValue(
      MavenSession session, MojoExecution mojoExecution, String propertyName) {
    try {
      PlexusConfiguration pomConfiguration = MavenUtils.getConfiguration(mojoExecution);
      PlexusConfiguration property = pomConfiguration.getChild(propertyName);
      if (property == null) {
        return null;
      }

      String propertyValue = property.getValue();
      TypeAwareExpressionEvaluator expressionEvaluator =
          new PluginParameterExpressionEvaluator(session, mojoExecution);
      return (String) expressionEvaluator.evaluate(propertyValue, String.class);

    } catch (ExpressionEvaluationException e) {
      LOGGER.warn(
          "Error while trying to resolve {} config property for mojo {}",
          propertyName,
          mojoExecution,
          e);
      return null;
    }
  }

  private static PlexusConfiguration getConfiguration(MojoExecution mojoExecution) {
    Xpp3Dom configuration = mojoExecution.getConfiguration();
    if (configuration == null) {
      return new XmlPlexusConfiguration("configuration");
    } else {
      return new XmlPlexusConfiguration(configuration);
    }
  }
}
