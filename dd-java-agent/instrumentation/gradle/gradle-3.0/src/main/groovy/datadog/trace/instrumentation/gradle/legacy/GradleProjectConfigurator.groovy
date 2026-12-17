package datadog.trace.instrumentation.gradle.legacy

import datadog.trace.api.Config
import datadog.trace.api.civisibility.JavaModuleUtils
import datadog.trace.api.civisibility.domain.BuildSessionSettings
import datadog.trace.api.config.CiVisibilityConfig
import datadog.trace.bootstrap.DatadogClassLoader
import datadog.trace.util.ConfigStrings
import datadog.trace.util.Strings
import org.gradle.api.Project
import org.gradle.api.Task

import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Applies CI Visibility configuration to instrumented Gradle projects:
 * <ul>
 *  <li>configures Java compilation tasks to use DD Javac Plugin</li>
 *  <li>configures forked test processes to run with tracer attached</li>
 * </ul>
 *
 * <p>
 * This class is written in Groovy to circumvent compile-time safety checks,
 * since some Gradle classes that are Java-specific are not available in
 * the classloader that loads this instrumentation code
 * (the classes are available in a child CL, but injecting instrumentation code there
 * is troublesome, since there seems to be no convenient place to hook into).
 *
 * <p>
 * Another reason compile-time checks would introduce unnecessary complexity is
 * that depending on the Gradle version, different calls have to be made
 * to achieve the same result (in particular, when configuring dependencies).
 */
class GradleProjectConfigurator {

  public static final GradleProjectConfigurator INSTANCE = new GradleProjectConfigurator()

  private static final String JACOCO_PLUGIN_ID = 'jacoco'
  private static final String JACOCO_AGENT_CONFIGURATION_NAME = 'jacocoAgent'
  private static final String JACOCO_ANT_CONFIGURATION_NAME = 'jacocoAnt'
  private static final String DEPENDENCY_VERIFICATION_WARNING_EMITTED =
  'datadog.civisibility.dependency-verification-warning-emitted'

  void configureTracer(Task task, Map<String, String> propagatedSystemProperties) {
    def config = Config.get()
    if (!config.isCiVisibilityAutoConfigurationEnabled()) {
      return
    }

    List<String> jvmArgs = new ArrayList<>(task.jvmArgs != null ? task.jvmArgs : Collections.<String> emptyList())

    // propagate to child process all "dd." system properties available in current process
    for (def e : propagatedSystemProperties.entrySet()) {
      jvmArgs.add("-D" + e.key + '=' + e.value)
    }

    def ciVisibilityDebugPort = config.ciVisibilityDebugPort
    if (ciVisibilityDebugPort != null) {
      jvmArgs.add(
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address="
        + ciVisibilityDebugPort)
    }

    String additionalArgs = config.ciVisibilityAdditionalChildProcessJvmArgs
    if (additionalArgs != null) {
      def project = task.getProject()
      def projectProperties = project.getProperties()
      def processedArgs = replaceProjectProperties(additionalArgs, projectProperties)
      def splitArgs = processedArgs.split(" ")
      jvmArgs.addAll(splitArgs)
    }

    String taskPath = task.getPath()
    jvmArgs.add("-D" + ConfigStrings.propertyNameToSystemPropertyName(CiVisibilityConfig.CIVISIBILITY_MODULE_NAME) + '=' + taskPath)

    jvmArgs.add("-javaagent:" + config.ciVisibilityAgentJarFile.toPath())

    // be sure to use setJvmArgs() and not jvmArgs()
    // as the latter will add the arguments rather than replacing them
    task.setJvmArgs(jvmArgs)
  }

  private static final Pattern PROJECT_PROPERTY_REFERENCE = Pattern.compile("\\\$\\{([^}]+)\\}")

  static String replaceProjectProperties(String s, Map<String, ?> projectProperties) {
    StringBuffer output = new StringBuffer()
    Matcher matcher = PROJECT_PROPERTY_REFERENCE.matcher(s)
    while (matcher.find()) {
      def propertyName = matcher.group(1)
      def propertyValue = projectProperties.get(propertyName)
      matcher.appendReplacement(output, Matcher.quoteReplacement(String.valueOf(propertyValue)))
    }
    matcher.appendTail(output)
    return output.toString()
  }

  void configureProject(Project project, BuildSessionSettings sessionSettings) {
    configureCompilerPlugin(project)
    configureJacoco(project, sessionSettings)
  }

  private void configureCompilerPlugin(Project project) {
    def config = Config.get()
    if (!config.ciVisibilityCompilerPluginAutoConfigurationEnabled) {
      return
    }

    def closure = { task ->
      if (!task.class.name.contains('JavaCompile')) {
        return
      }

      if (!task.hasProperty('options') || !task.options.hasProperty('compilerArgs') || !task.hasProperty('classpath')) {
        // not a JavaCompile task?
        return
      }

      if (task.options.hasProperty('fork') && task.options.fork
        && task.options.hasProperty('forkOptions') && task.options.forkOptions.executable != null) {
        // a non-standard compiler is likely to be used
        return
      }

      String compilerPluginVersion = config.getCiVisibilityCompilerPluginVersion()
      def ddJavacPlugin = project.configurations.detachedConfiguration(project.dependencies.create("com.datadoghq:dd-javac-plugin:$compilerPluginVersion"))
      def ddJavacPluginClient = project.configurations.detachedConfiguration(project.dependencies.create("com.datadoghq:dd-javac-plugin-client:$compilerPluginVersion"))

      disableDependencyVerificationIfConfigured(project, ddJavacPlugin)
      disableDependencyVerificationIfConfigured(project, ddJavacPluginClient)

      def originalClasspath = task.classpath
      task.classpath = (originalClasspath ?: project.files([])) + ddJavacPluginClient.asFileTree

      if (task.options.hasProperty('annotationProcessorPath')) {
        task.options.annotationProcessorPath = (task.options.annotationProcessorPath ?: project.files([])) + ddJavacPlugin
        task.options.compilerArgs += '-Xplugin:DatadogCompilerPlugin'
      } else {
        // for legacy Gradle versions
        task.options.compilerArgs += ['-processorpath', ddJavacPlugin.asPath, '-Xplugin:DatadogCompilerPlugin']
      }

      // disable compiler warnings related to annotation processing,
      // since "fail-on-warning" linters might complain about the annotation that the compiler plugin injects
      task.options.compilerArgs += '-Xlint:-processing'

      task.doFirst {
        addModuleReadArgs(task, originalClasspath)
      }
    }

    if (project.tasks.respondsTo("configureEach", Closure)) {
      project.tasks.configureEach closure
    } else {
      // for legacy Gradle versions
      project.tasks.all closure
    }
  }

  private void addModuleReadArgs(def task, def originalClasspath) {
    try {
      Collection<File> moduleInfoFiles = Collections.emptyList()
      if (task.hasProperty('source') && task.source != null) {
        def sources = task.source
        if (sources.respondsTo('matching', Closure)) {
          moduleInfoFiles = sources.matching { include '**/module-info.java' }.files
        } else if (sources.hasProperty('files')) {
          moduleInfoFiles = sources.files.findAll { it.name == 'module-info.java' }
        }
      }

      boolean inferModulePath = false
      if (task.hasProperty('modularity') && task.modularity != null
        && task.modularity.hasProperty('inferModulePath') && task.modularity.inferModulePath != null) {
        inferModulePath = Boolean.TRUE.equals(task.modularity.inferModulePath.getOrElse(Boolean.FALSE))
      }

      List<String> existingArgs = new ArrayList<>()
      JavaModuleUtils.addStringArguments(existingArgs, task.options.compilerArgs)
      if (task.options.hasProperty('compilerArgumentProviders') && task.options.compilerArgumentProviders != null) {
        for (def provider : task.options.compilerArgumentProviders) {
          if (provider?.respondsTo('asArguments')) {
            try {
              JavaModuleUtils.addStringArguments(existingArgs, provider.asArguments())
            } catch (Exception ignored) {
              // ignore provider failures while scanning existing args
            }
          }
        }
      }

      Iterable<File> classpathFiles = originalClasspath != null ? originalClasspath.files : Collections.emptyList()
      int compilerJavaVersion = resolveCompilerJavaVersion(task)
      Set<String> modules = JavaModuleUtils.resolveModulesRequiringUnnamedRead(
        moduleInfoFiles, classpathFiles, inferModulePath, existingArgs, compilerJavaVersion)
      for (String moduleName : modules) {
        task.options.compilerArgs += ['--add-reads', moduleName + '=ALL-UNNAMED']
      }
    } catch (Exception e) {
      task.project.logger.debug("Could not resolve JPMS modules for compiler plugin arguments", e)
    }
  }

  private static int resolveCompilerJavaVersion(def task) {
    int jdkVersion = -1
    try {
      if (task.hasProperty('javaCompiler') && task.javaCompiler != null && task.javaCompiler.present) {
        jdkVersion = task.javaCompiler.get().metadata.languageVersion.asInt()
      }
    } catch (Exception ignored) {
      // fall back to forkOptions.javaHome / current JVM
    }
    if (jdkVersion <= 0 && task.options.hasProperty('fork') && task.options.fork
      && task.options.hasProperty('forkOptions') && task.options.forkOptions?.javaHome != null) {
      jdkVersion = JavaModuleUtils.readJavaMajorVersionFromJavaHome(task.options.forkOptions.javaHome)
    }

    int taskTargetVersion = -1
    try {
      if (task.options.hasProperty('release') && task.options.release != null && task.options.release.present) {
        def release = task.options.release.getOrNull()
        if (release != null) {
          taskTargetVersion = ((Number) release).intValue()
        }
      }
    } catch (Exception ignored) {
      // fall back to targetCompatibility
    }
    if (taskTargetVersion <= 0 && task.hasProperty('targetCompatibility') && task.targetCompatibility != null) {
      taskTargetVersion = JavaModuleUtils.parseJavaMajorVersion(task.targetCompatibility.toString())
    }

    return JavaModuleUtils.resolveEffectiveJavaVersion(jdkVersion, taskTargetVersion)
  }

  private void configureJacoco(Project project, BuildSessionSettings sessionSettings) {
    def config = Config.get()
    if (!config.isCiVisibilityJacocoPluginVersionProvided() && !sessionSettings.isCoverageReportUploadEnabled()) {
      return
    }

    if (project.plugins.hasPlugin(JACOCO_PLUGIN_ID)) {
      // Jacoco is already configured for this project
      return
    }

    project.apply("plugin": JACOCO_PLUGIN_ID)
    project.jacoco.toolVersion = config.ciVisibilityJacocoPluginVersion

    def jacocoConfigurations = project.configurations.findAll {
      it.name == JACOCO_AGENT_CONFIGURATION_NAME || it.name == JACOCO_ANT_CONFIGURATION_NAME
    }
    for (def jacocoConfiguration : jacocoConfigurations) {
      disableDependencyVerificationIfConfigured(project, jacocoConfiguration)
    }

    def coverageIncludedPackages = sessionSettings.getCoverageIncludedPackages()
    def coverageExcludedPackages = sessionSettings.getCoverageExcludedPackages()
    forEveryTestTask project, { task ->
      task.jacoco.excludeClassLoaders += [DatadogClassLoader.name]

      for (String includedPackage : coverageIncludedPackages) {
        if (Strings.isNotBlank(includedPackage)) {
          task.jacoco.includes += includedPackage
        }
      }
      for (String excludedPackage : coverageExcludedPackages) {
        if (Strings.isNotBlank(excludedPackage)) {
          task.jacoco.excludes += excludedPackage
        }
      }
    }
  }

  private static void disableDependencyVerificationIfConfigured(Project project, def configuration) {
    if (Config.get().ciVisibilityGradleDependencyVerificationEnabled
      || !configuration.resolutionStrategy.respondsTo("disableDependencyVerification")) {
      return
    }

    if (project.rootProject.file('gradle/verification-metadata.xml').isFile()) {
      def extraProperties = project.rootProject.extensions.extraProperties
      if (!extraProperties.has(DEPENDENCY_VERIFICATION_WARNING_EMITTED)) {
        extraProperties.set(DEPENDENCY_VERIFICATION_WARNING_EMITTED, true)
        project.logger.warn(
          "Datadog Test Optimization disabled Gradle dependency verification for dependencies "
          + "injected into this build. To keep verification enabled, set "
          + "DD_CIVISIBILITY_GRADLE_DEPENDENCY_VERIFICATION_ENABLED=true and add "
          + "the Datadog compiler plugin and injected JaCoCo dependencies to "
          + "gradle/verification-metadata.xml. If the metadata is not updated, Gradle will "
          + "fail the build while resolving these dependencies.")
      }
    }
    configuration.resolutionStrategy.disableDependencyVerification()
  }

  private static void forEveryTestTask(Project project, Closure closure) {
    def c = { task ->
      if (GradleUtils.isTestTask(task)) {
        closure task
      }
    }

    if (project.tasks.respondsTo("configureEach", Closure)) {
      project.tasks.configureEach c
    } else {
      // for legacy Gradle versions
      project.tasks.all c
    }
  }
}
