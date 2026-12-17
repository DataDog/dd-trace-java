package datadog.trace.instrumentation.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.JavaModuleUtils;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.gradle.api.Project;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.process.CommandLineArgumentProvider;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaCompilerPluginArgumentsProviderTest {

  @TempDir Path tempDir;

  @Test
  void argumentsProviderHandlesClasspathModularWhiteboxAddModulesAndReentrancy()
      throws IOException {
    Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
    project.getPluginManager().apply("java");

    Path mainModuleInfo = tempDir.resolve("src/main/java/module-info.java");
    Files.createDirectories(mainModuleInfo.getParent());
    Files.write(mainModuleInfo, "module example.app {}\n".getBytes(StandardCharsets.UTF_8));

    Path testSource = tempDir.resolve("src/test/java/ExampleTest.java");
    Files.createDirectories(testSource.getParent());
    Files.write(testSource, "class ExampleTest {}\n".getBytes(StandardCharsets.UTF_8));

    JavaCompile compileJava = (JavaCompile) project.getTasks().getByName("compileJava");
    JavaCompile compileTestJava = (JavaCompile) project.getTasks().getByName("compileTestJava");

    JavaCompilerPluginArgumentsProvider mainProvider =
        new JavaCompilerPluginArgumentsProvider(
            compileJava.getSource().matching(p -> p.include("**/module-info.java")),
            compileJava.getClasspath(),
            compileJava.getModularity().getInferModulePath(),
            compileJava.getOptions(),
            compileJava.getJavaCompiler(),
            compileJava.getTargetCompatibility());
    compileJava.getOptions().getCompilerArgumentProviders().add(mainProvider);

    assertEquals(
        Arrays.asList(
            "-Xplugin:DatadogCompilerPlugin",
            "-Xlint:-processing",
            "--add-reads",
            "example.app=ALL-UNNAMED"),
        toList(mainProvider.asArguments()));

    JavaCompilerPluginArgumentsProvider testProvider =
        new JavaCompilerPluginArgumentsProvider(
            compileTestJava.getSource().matching(p -> p.include("**/module-info.java")),
            compileTestJava.getClasspath(),
            compileTestJava.getModularity().getInferModulePath(),
            compileTestJava.getOptions(),
            compileTestJava.getJavaCompiler(),
            compileTestJava.getTargetCompatibility());
    compileTestJava.getOptions().getCompilerArgumentProviders().add(testProvider);

    assertEquals(
        Arrays.asList("-Xplugin:DatadogCompilerPlugin", "-Xlint:-processing"),
        toList(testProvider.asArguments()));

    // Unnamed compilation with --module-path + --add-modules resolves compiled module-info.class
    Path compiledDep = compileModule("example.dep", "dep", "Dep");
    JavaModuleUtils.ModuleInfo depInfo =
        JavaModuleUtils.readModuleInfoFromClassFile(compiledDep.resolve("module-info.class"));
    assertNotNull(depInfo);
    assertEquals("example.dep", depInfo.name);
    assertTrue(depInfo.requires.contains("java.base"));

    CommandLineArgumentProvider addModulesProvider =
        () ->
            Arrays.asList(
                "--module-path",
                compiledDep.toAbsolutePath().toString(),
                "--add-modules",
                "example.dep");
    compileTestJava.getOptions().getCompilerArgumentProviders().add(addModulesProvider);
    assertEquals(
        Arrays.asList(
            "-Xplugin:DatadogCompilerPlugin",
            "-Xlint:-processing",
            "--add-reads",
            "example.dep=ALL-UNNAMED"),
        toList(testProvider.asArguments()));

    // Add a whitebox --patch-module provider and a re-entrant provider inspecting all providers
    CommandLineArgumentProvider whiteboxProvider =
        () -> Arrays.asList("--patch-module", "example.app=" + tempDir.resolve("src/test/java"));
    CommandLineArgumentProvider reentrantProvider =
        () -> {
          List<String> nested = new ArrayList<>();
          for (CommandLineArgumentProvider p :
              compileTestJava.getOptions().getCompilerArgumentProviders()) {
            if (p != null && p.getClass() == JavaCompilerPluginArgumentsProvider.class) {
              for (String s : p.asArguments()) {
                nested.add(s);
              }
            }
          }
          return Collections.emptyList();
        };
    compileTestJava.getOptions().getCompilerArgumentProviders().add(whiteboxProvider);
    compileTestJava.getOptions().getCompilerArgumentProviders().add(reentrantProvider);

    assertEquals(
        Arrays.asList(
            "-Xplugin:DatadogCompilerPlugin",
            "-Xlint:-processing",
            "--add-reads",
            "example.app=ALL-UNNAMED",
            "--add-reads",
            "example.dep=ALL-UNNAMED"),
        toList(testProvider.asArguments()));
  }

  @Test
  void argumentsProviderRespectsCompilerReleaseForMultiReleaseJarAndLimitModules()
      throws IOException {
    Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
    project.getPluginManager().apply("java");

    JavaCompile compileTask = (JavaCompile) project.getTasks().getByName("compileTestJava");
    compileTask.getOptions().getRelease().set(17);

    // Multi-release JAR whose only module-info.class is under META-INF/versions/99/ (newer than 17)
    Path compiledFuture = compileModule("example.future", "future", "FutureLib");
    Path mrJar = tempDir.resolve("example-lib.jar");
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().putValue("Multi-Release", "true");
    try (JarOutputStream jos =
        new JarOutputStream(new FileOutputStream(mrJar.toFile()), manifest)) {
      jos.putNextEntry(new JarEntry("future/FutureLib.class"));
      jos.write(Files.readAllBytes(compiledFuture.resolve("future/FutureLib.class")));
      jos.closeEntry();
      jos.putNextEntry(new JarEntry("META-INF/versions/99/module-info.class"));
      jos.write(Files.readAllBytes(compiledFuture.resolve("module-info.class")));
      jos.closeEntry();
    }

    compileTask
        .getOptions()
        .setCompilerArgs(
            Arrays.asList(
                "--module-path",
                mrJar.toAbsolutePath().toString(),
                "--add-modules",
                "ALL-MODULE-PATH"));

    JavaCompilerPluginArgumentsProvider provider =
        new JavaCompilerPluginArgumentsProvider(
            compileTask.getSource().matching(p -> p.include("**/module-info.java")),
            compileTask.getClasspath(),
            compileTask.getModularity().getInferModulePath(),
            compileTask.getOptions(),
            compileTask.getJavaCompiler(),
            compileTask.getTargetCompatibility());

    assertEquals(
        Arrays.asList("-Xplugin:DatadogCompilerPlugin", "-Xlint:-processing"),
        toList(provider.asArguments()));

    // --limit-modules restricts ALL-MODULE-PATH to observable modules (dep + transitive, not other)
    Path modDir = tempDir.resolve("exploded-modules");
    Path depDir = compileModuleInto(modDir.resolve("example.dep"), "example.dep", "dep", "Dep");
    compileModuleInto(modDir.resolve("example.other"), "example.other", "other", "Other");
    assertTrue(Files.isRegularFile(depDir.resolve("module-info.class")));

    compileTask
        .getOptions()
        .setCompilerArgs(
            Arrays.asList(
                "--module-path",
                modDir.toAbsolutePath().toString(),
                "--add-modules",
                "ALL-MODULE-PATH",
                "--limit-modules",
                "java.base,example.dep",
                "-Werror"));

    assertEquals(
        Arrays.asList(
            "-Xplugin:DatadogCompilerPlugin",
            "-Xlint:-processing",
            "--add-reads",
            "example.dep=ALL-UNNAMED"),
        toList(provider.asArguments()));
  }

  private Path compileModule(String moduleName, String pkg, String className) throws IOException {
    return compileModuleInto(tempDir.resolve("out-" + moduleName), moduleName, pkg, className);
  }

  private Path compileModuleInto(Path outDir, String moduleName, String pkg, String className)
      throws IOException {
    Path srcDir = tempDir.resolve("src-" + moduleName);
    Path pkgDir = srcDir.resolve(pkg);
    Files.createDirectories(pkgDir);
    Files.createDirectories(outDir);

    Path moduleInfoFile = srcDir.resolve("module-info.java");
    Path classFile = pkgDir.resolve(className + ".java");
    Files.write(
        moduleInfoFile,
        ("module " + moduleName + " { exports " + pkg + "; }\n").getBytes(StandardCharsets.UTF_8));
    Files.write(
        classFile,
        ("package " + pkg + "; public class " + className + " { public " + className + "() {} }\n")
            .getBytes(StandardCharsets.UTF_8));

    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "System JavaCompiler is required for JPMS tests");
    int rc =
        compiler.run(
            null,
            null,
            null,
            "-d",
            outDir.toAbsolutePath().toString(),
            moduleInfoFile.toAbsolutePath().toString(),
            classFile.toAbsolutePath().toString());
    assertEquals(0, rc, "Failed to compile test module " + moduleName);
    assertTrue(new File(outDir.toFile(), "module-info.class").isFile());
    return outDir;
  }

  private static List<String> toList(Iterable<String> iterable) {
    List<String> result = new ArrayList<>();
    for (String s : iterable) {
      result.add(s);
    }
    return result;
  }
}
