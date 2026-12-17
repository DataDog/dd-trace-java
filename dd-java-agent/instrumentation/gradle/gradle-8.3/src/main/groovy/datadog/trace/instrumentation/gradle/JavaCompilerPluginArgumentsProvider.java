package datadog.trace.instrumentation.gradle;

import datadog.trace.api.civisibility.JavaModuleUtils;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileTree;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.jvm.toolchain.JavaCompiler;
import org.gradle.process.CommandLineArgumentProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JavaCompilerPluginArgumentsProvider implements CommandLineArgumentProvider {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(JavaCompilerPluginArgumentsProvider.class);

  private static final ThreadLocal<Set<JavaCompilerPluginArgumentsProvider>> RESOLVING =
      new ThreadLocal<>();

  private final FileTree moduleInfoFiles;
  private final FileCollection classpath;
  private final Provider<Boolean> inferModulePath;
  private final CompileOptions options;
  private final Provider<JavaCompiler> javaCompiler;
  private final String targetCompatibility;

  public JavaCompilerPluginArgumentsProvider(
      FileTree moduleInfoFiles,
      FileCollection classpath,
      Provider<Boolean> inferModulePath,
      CompileOptions options,
      Provider<JavaCompiler> javaCompiler,
      String targetCompatibility) {
    this.moduleInfoFiles = moduleInfoFiles;
    this.classpath = classpath;
    this.inferModulePath = inferModulePath;
    this.options = options;
    this.javaCompiler = javaCompiler;
    this.targetCompatibility = targetCompatibility;
  }

  @Override
  public Iterable<String> asArguments() {
    List<String> arguments = new ArrayList<>();
    arguments.add("-Xplugin:DatadogCompilerPlugin");

    // disable compiler warnings related to annotation processing,
    // since "fail-on-warning" linters might complain about the annotation that the compiler plugin
    // injects
    arguments.add("-Xlint:-processing");

    Set<JavaCompilerPluginArgumentsProvider> active = RESOLVING.get();
    if (active != null && active.contains(this)) {
      return arguments;
    }

    boolean createdSet = false;
    if (active == null) {
      active = Collections.newSetFromMap(new IdentityHashMap<>());
      RESOLVING.set(active);
      createdSet = true;
    }
    active.add(this);
    try {
      boolean shouldInferModulePath =
          inferModulePath != null && Boolean.TRUE.equals(inferModulePath.getOrElse(Boolean.FALSE));
      List<String> existingArgs = collectExistingCompilerArgs();
      int compilerJavaVersion = resolveCompilerJavaVersion();
      Set<String> modules =
          JavaModuleUtils.resolveModulesRequiringUnnamedRead(
              moduleInfoFiles != null ? moduleInfoFiles.getFiles() : Collections.emptyList(),
              classpath,
              shouldInferModulePath,
              existingArgs,
              compilerJavaVersion);
      for (String moduleName : modules) {
        arguments.add("--add-reads");
        arguments.add(moduleName + "=ALL-UNNAMED");
      }
    } catch (Exception e) {
      LOGGER.debug("Could not resolve JPMS modules for compiler plugin arguments", e);
    } finally {
      active.remove(this);
      if (createdSet || active.isEmpty()) {
        RESOLVING.remove();
      }
    }

    return arguments;
  }

  private int resolveCompilerJavaVersion() {
    int jdkVersion = -1;
    if (javaCompiler != null) {
      try {
        JavaCompiler compiler = javaCompiler.getOrNull();
        if (compiler != null) {
          jdkVersion = compiler.getMetadata().getLanguageVersion().asInt();
        }
      } catch (Exception e) {
        LOGGER.debug("Could not read Java toolchain compiler version", e);
      }
    }
    if (jdkVersion <= 0 && options != null && options.isFork()) {
      File javaHome = options.getForkOptions().getJavaHome();
      if (javaHome != null) {
        jdkVersion = JavaModuleUtils.readJavaMajorVersionFromJavaHome(javaHome);
      }
    }

    int taskTargetVersion = -1;
    if (options != null && options.getRelease().isPresent()) {
      Integer release = options.getRelease().getOrNull();
      if (release != null) {
        taskTargetVersion = release;
      }
    }
    if (taskTargetVersion <= 0 && targetCompatibility != null) {
      taskTargetVersion = JavaModuleUtils.parseJavaMajorVersion(targetCompatibility);
    }

    return JavaModuleUtils.resolveEffectiveJavaVersion(jdkVersion, taskTargetVersion);
  }

  private List<String> collectExistingCompilerArgs() {
    if (options == null) {
      return Collections.emptyList();
    }
    List<String> existingArgs = new ArrayList<>();
    JavaModuleUtils.addStringArguments(existingArgs, options.getCompilerArgs());
    List<CommandLineArgumentProvider> providers = options.getCompilerArgumentProviders();
    if (providers != null) {
      for (CommandLineArgumentProvider provider : providers) {
        if (provider == null || provider == this) {
          continue;
        }
        try {
          JavaModuleUtils.addStringArguments(existingArgs, provider.asArguments());
        } catch (Exception e) {
          LOGGER.debug(
              "Could not read compiler arguments from provider {}", provider.getClass(), e);
        }
      }
    }
    return existingArgs;
  }
}
