package datadog.trace.instrumentation.maven3;

import datadog.trace.api.civisibility.domain.JavaAgent;
import datadog.trace.config.inversion.ConfigHelper;
import datadog.trace.util.MethodHandles;
import datadog.trace.util.Strings;
import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Method;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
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
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import org.apache.maven.BuildFailureException;
import org.apache.maven.cli.CLIManager;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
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

  public static JavaAgent getJacocoAgent(
      MavenSession session, MavenProject project, MojoExecution mojoExecution) {
    File workingDir = getWorkingDirectory(session, project, mojoExecution);
    JavaAgent jacocoAgent =
        parseJacocoAgent(getArgLine(session, project, mojoExecution), workingDir);
    if (jacocoAgent != null) {
      return jacocoAgent;
    }
    Properties projectProperties = project != null ? project.getProperties() : null;
    if (projectProperties != null) {
      String jacocoArgLineProperty =
          MavenProjectConfigurator.getInjectedJacocoArgLineProperty(project);
      return parseJacocoAgent(projectProperties.getProperty(jacocoArgLineProperty), workingDir);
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
          workingDir = new File(baseDir, workingDir.getPath());
        }
      }
      workingDir = normalizeFile(workingDir);
      return replaceForkPlaceholdersInPath(workingDir);
    } catch (Exception e) {
      LOGGER.debug(
          "Error while trying to resolve workingDirectory config property for mojo {}",
          mojoExecution,
          e);
      return baseDir;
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

  private static String replaceForkPlaceholders(String value) {
    return value
        .replace(SUREFIRE_THREAD_NUMBER_PLACEHOLDER, "1")
        .replace(SUREFIRE_FORK_NUMBER_PLACEHOLDER, "1");
  }

  private static File replaceForkPlaceholdersInPath(File path) {
    if (!containsForkPlaceholder(path.getPath())) {
      return path;
    }
    Deque<String> segments = new ArrayDeque<>();
    File current = path;
    while (current != null && current.getParentFile() != null && !current.exists()) {
      segments.addFirst(replaceForkPlaceholders(current.getName()));
      current = current.getParentFile();
    }
    if (current == null) {
      return path;
    }
    File resolved = current;
    for (String segment : segments) {
      resolved = new File(resolved, segment);
    }
    return resolved;
  }

  @Nullable
  static JavaAgent parseJacocoAgent(@Nullable String resolvedArgLineValue) {
    return parseJacocoAgent(resolvedArgLineValue, null);
  }

  @Nullable
  static JavaAgent parseJacocoAgent(@Nullable String resolvedArgLineValue, @Nullable File baseDir) {
    String rawArg = extractJacocoAgentArg(resolvedArgLineValue, baseDir);
    if (rawArg == null) {
      return null;
    }
    String unquoted = stripOuterQuotes(rawArg);
    int agentArgsBegin = unquoted.indexOf('=');
    if (agentArgsBegin < 0) {
      return new JavaAgent(stripOuterQuotes(unquoted.substring(JAVAAGENT_PREFIX.length())), null);
    }
    String path = stripOuterQuotes(unquoted.substring(JAVAAGENT_PREFIX.length(), agentArgsBegin));
    String agentArgs = unquoted.substring(agentArgsBegin + 1);
    return new JavaAgent(path, agentArgs);
  }

  @Nullable
  static String extractJacocoAgentArg(@Nullable String resolvedArgLineValue) {
    return extractJacocoAgentArg(resolvedArgLineValue, null);
  }

  @Nullable
  static String extractJacocoAgentArg(
      @Nullable String resolvedArgLineValue, @Nullable File baseDir) {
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
      char quote = 0;
      while (i < len) {
        char c = resolvedArgLineValue.charAt(i);
        if (quote != 0) {
          if (c == quote) {
            quote = 0;
          } else if (c == '\\' && quote == '"' && i + 1 < len) {
            i++;
          }
        } else if (c == '"' || c == '\'') {
          quote = c;
        } else if (Character.isWhitespace(c)) {
          break;
        }
        i++;
      }
      String rawToken = resolvedArgLineValue.substring(start, i);
      String unquoted = stripOuterQuotes(rawToken);
      if (isJacocoJavaAgentArg(unquoted, baseDir)) {
        return rawToken;
      }
    }
    return null;
  }

  private static boolean isJacocoJavaAgentArg(String arg, @Nullable File baseDir) {
    if (!arg.startsWith(JAVAAGENT_PREFIX)) {
      return false;
    }
    int agentArgsBegin = arg.indexOf('=');
    String rawPath =
        agentArgsBegin < 0
            ? arg.substring(JAVAAGENT_PREFIX.length())
            : arg.substring(JAVAAGENT_PREFIX.length(), agentArgsBegin);
    String path = stripOuterQuotes(rawPath);
    if (Strings.isBlank(path)) {
      return false;
    }
    File jarFile = resolveAgentFile(path, baseDir);
    if (jarFile != null && jarFile.isFile()) {
      Boolean verifiedByManifest = isJacocoAgentJar(jarFile);
      if (verifiedByManifest != null) {
        return verifiedByManifest;
      }
    }
    int lastSeparator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
    String fileName = lastSeparator >= 0 ? path.substring(lastSeparator + 1) : path;
    return fileName.toLowerCase(Locale.ROOT).contains("jacoco");
  }

  @Nullable
  private static File resolveAgentFile(String path, @Nullable File baseDir) {
    File file = new File(path);
    if (!file.isAbsolute() && baseDir != null) {
      file = new File(baseDir, path);
    }
    file = normalizeFile(file);
    if (!file.isFile() && containsForkPlaceholder(path)) {
      String resolvedPath = replaceForkPlaceholders(path);
      File forkFile = new File(resolvedPath);
      if (!forkFile.isAbsolute() && baseDir != null) {
        forkFile = new File(baseDir, resolvedPath);
      }
      return normalizeFile(forkFile);
    }
    return file;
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

  private static String stripOuterQuotes(String token) {
    if (token.length() >= 2) {
      char first = token.charAt(0);
      char last = token.charAt(token.length() - 1);
      if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
        return token.substring(1, token.length() - 1);
      }
    }
    return token;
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
      for (String key : projectProperties.stringPropertyNames()) {
        String field = "@{" + key + "}";
        if (resolvedArgLineValue.contains(field)) {
          String value = projectProperties.getProperty(key, "");
          if (value.isEmpty()
              && key.equals(sharedCliPropertyName)
              && sharedCliPropertyValue != null) {
            value = sharedCliPropertyValue;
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
