package datadog.trace.instrumentation.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.JavaModuleUtils;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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

class JavaModuleUtilsTest {

  @TempDir Path tempDir;

  @Test
  void parseStandardModuleInfoSource() {
    String source =
        "/// FastCSV – an RFC 4180 compliant CSV library for Java.\n"
            + "module de.siegmar.fastcsv {\n"
            + "    exports de.siegmar.fastcsv.reader;\n"
            + "    exports de.siegmar.fastcsv.writer;\n"
            + "}\n";

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.parseModuleInfoSource(source);
    assertNotNull(info);
    assertEquals("de.siegmar.fastcsv", info.name);
    assertEquals(Collections.emptyList(), info.requires);
  }

  @Test
  void parseOpenModuleWithRequiresModifiers() {
    String source =
        "open module common {\n"
            + "    requires transitive de.siegmar.fastcsv;\n"
            + "    requires static org.optional.dep;\n"
            + "    requires static transitive com.example.both;\n"
            + "    requires transitive static com.example.reverse;\n"
            + "    requires com.example.plain;\n"
            + "    exports testutil;\n"
            + "}\n";

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.parseModuleInfoSource(source);
    assertNotNull(info);
    assertEquals("common", info.name);
    assertEquals(
        Arrays.asList(
            "de.siegmar.fastcsv",
            "org.optional.dep",
            "com.example.both",
            "com.example.reverse",
            "com.example.plain"),
        info.requires);
  }

  @Test
  void parseModuleInfoWithCommentsImportsAndAnnotations() {
    String source =
        "\uFEFF/* module fake.in.comment { requires nope; } */\n"
            + "// module also.fake {\n"
            + "import java.lang.Deprecated;\n"
            + "@Deprecated(since = \"1.0) { module fake }\", forRemoval = true)\n"
            + "@SuppressWarnings({\"module\", \"exports\"})\n"
            + "open\n"
            + "module com.example . module . open\n"
            + "{\n"
            + "    requires transitive;\n"
            + "    requires transitive.api;\n"
            + "    requires transitive com.example.dep;\n"
            + "}\n";

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.parseModuleInfoSource(source);
    assertNotNull(info);
    assertEquals("com.example.module.open", info.name);
    assertEquals(Arrays.asList("transitive", "transitive.api", "com.example.dep"), info.requires);
  }

  @Test
  void parseInvalidModuleInfoReturnsNull() {
    assertNull(JavaModuleUtils.parseModuleInfoSource(null));
    assertNull(JavaModuleUtils.parseModuleInfoSource(""));
    assertNull(JavaModuleUtils.parseModuleInfoSource("package foo; class Bar {}"));
    assertNull(JavaModuleUtils.parseModuleInfoSource("module missing.brace"));
  }

  @Test
  void parseCompiledModuleInfoClassAndFutureMajorVersion() throws IOException {
    Path modDir = compileModule("mod.dep", Collections.emptyList(), "dep", "Dep");
    Path classFile = modDir.resolve("module-info.class");
    assertTrue(Files.isRegularFile(classFile));

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.readModuleInfoFromClassFile(classFile);
    assertNotNull(info);
    assertEquals("mod.dep", info.name);
    assertTrue(info.requires.contains("java.base"));

    // Simulate a module-info.class compiled by a newer toolchain JDK than the Gradle daemon
    byte[] bytes = Files.readAllBytes(classFile);
    bytes[6] = 0;
    bytes[7] = 99;
    JavaModuleUtils.ModuleInfo futureInfo =
        JavaModuleUtils.parseModuleInfoClass(new ByteArrayInputStream(bytes));
    assertNotNull(futureInfo);
    assertEquals("mod.dep", futureInfo.name);
    assertTrue(futureInfo.requires.contains("java.base"));
  }

  @Test
  void readModuleInfoFromRegularAndMultiReleaseJars() throws IOException {
    Path modADir = compileModule("mod.regular", Collections.emptyList(), "reg", "Reg");
    File regularJar =
        createJar(
            tempDir.resolve("regular.jar").toFile(),
            false,
            Collections.singletonMap(
                "module-info.class", Files.readAllBytes(modADir.resolve("module-info.class"))));
    JavaModuleUtils.ModuleInfo regularInfo = JavaModuleUtils.readModuleInfoFromJar(regularJar);
    assertNotNull(regularInfo);
    assertEquals("mod.regular", regularInfo.name);

    Path modBDir = compileModule("mod.multirelease", Collections.emptyList(), "mr", "Mr");
    File mrJar =
        createJar(
            tempDir.resolve("mr.jar").toFile(),
            true,
            Collections.singletonMap(
                "META-INF/versions/17/module-info.class",
                Files.readAllBytes(modBDir.resolve("module-info.class"))));
    JavaModuleUtils.ModuleInfo mrInfo = JavaModuleUtils.readModuleInfoFromJar(mrJar);
    assertNotNull(mrInfo);
    assertEquals("mod.multirelease", mrInfo.name);

    File nonModularJar =
        createJar(
            tempDir.resolve("plain.jar").toFile(),
            false,
            Collections.singletonMap("dummy.txt", "hello".getBytes(StandardCharsets.UTF_8)));
    assertNull(JavaModuleUtils.readModuleInfoFromJar(nonModularJar));
  }

  @Test
  void resolveReturnsEmptyForClasspathCompilation() throws IOException {
    Path mainOut = compileModule("mod.main", Collections.emptyList(), "mainpkg", "Main");
    Set<String> modules =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.singletonList(mainOut.toFile()),
            true,
            Arrays.asList("-Xlint:all", "-Werror"));
    assertEquals(Collections.emptySet(), modules);
  }

  @Test
  void resolveTransitiveRequiresAndSkipsUnrequiredAndAbsentStaticModules() throws IOException {
    Path modC = compileModule("mod.c", Collections.emptyList(), "c", "C");
    Path modB =
        compileModule(
            "mod.b", Collections.singletonList(modC), "b", "B", "requires transitive mod.c;");
    Path modUnused = compileModule("mod.unused", Collections.emptyList(), "u", "U");

    Path modASource = tempDir.resolve("mod-a/module-info.java");
    Files.createDirectories(modASource.getParent());
    Files.write(
        modASource,
        ("open module mod.a {\n"
                + "  requires mod.b;\n"
                + "  requires static mod.absent;\n"
                + "}\n")
            .getBytes(StandardCharsets.UTF_8));

    Set<String> modules =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(modASource.toFile()),
            Arrays.asList(modB.toFile(), modC.toFile(), modUnused.toFile()),
            true,
            Collections.emptyList());

    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.a", "mod.b", "mod.c")), modules);
    assertFalse(modules.contains("mod.unused"));
    assertFalse(modules.contains("mod.absent"));
    assertFalse(modules.contains("java.base"));
  }

  @Test
  void resolveWhiteboxPatchModuleAndTransitiveDependencies() throws IOException {
    Path modC = compileModule("mod.c", Collections.emptyList(), "c", "C");
    Path modB =
        compileModule(
            "mod.b", Collections.singletonList(modC), "b", "B", "requires transitive mod.c;");

    Set<String> modules =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            true,
            Arrays.asList(
                "--module-path",
                modB.toAbsolutePath() + File.pathSeparator + modC.toAbsolutePath(),
                "--patch-module",
                "mod.b=" + tempDir.resolve("test-src")));

    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.b", "mod.c")), modules);
  }

  @Test
  void resolveRespectsInferModulePathFalseAndDeduplicatesExistingAddReads() throws IOException {
    Path modC = compileModule("mod.c", Collections.emptyList(), "c", "C");
    Path modASource = tempDir.resolve("mod-no-infer/module-info.java");
    Files.createDirectories(modASource.getParent());
    Files.write(modASource, "module mod.a { requires mod.c; }\n".getBytes(StandardCharsets.UTF_8));

    // When inferModulePath is false, classpath is not treated as module-path
    Set<String> withoutExplicitPath =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(modASource.toFile()),
            Collections.singletonList(modC.toFile()),
            false,
            Collections.emptyList());
    assertEquals(Collections.singleton("mod.a"), withoutExplicitPath);

    // Explicit -p is still honored, and already-present --add-reads is skipped
    Set<String> withExplicitPathAndExistingRead =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(modASource.toFile()),
            Collections.emptyList(),
            false,
            Arrays.asList("-p", modC.toAbsolutePath().toString(), "--add-reads=mod.a=ALL-UNNAMED"));
    assertEquals(Collections.singleton("mod.c"), withExplicitPathAndExistingRead);

    // Explicit --module-path pointing to a directory containing modular JARs
    Path moduleJarDir = tempDir.resolve("module-jars");
    Files.createDirectories(moduleJarDir);
    createJar(
        moduleJarDir.resolve("mod-c.jar").toFile(),
        false,
        Collections.singletonMap(
            "module-info.class", Files.readAllBytes(modC.resolve("module-info.class"))));
    Set<String> fromModuleDirContainer =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(modASource.toFile()),
            Collections.emptyList(),
            false,
            Arrays.asList("--module-path=" + moduleJarDir.toAbsolutePath()));
    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.a", "mod.c")), fromModuleDirContainer);

    // Non-String CharSequence entries (e.g., Groovy GString) convert cleanly via toString()
    List<String> collected = new ArrayList<>();
    JavaModuleUtils.addStringArguments(
        collected, Arrays.asList(new StringBuilder("--patch-module"), null, "mod.a=src"));
    assertEquals(Arrays.asList("--patch-module", "mod.a=src"), collected);
  }

  @Test
  void argumentsProviderHandlesClasspathModularWhiteboxAndReentrancy() throws IOException {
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
            compileJava.getOptions());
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
            compileTestJava.getOptions());
    compileTestJava.getOptions().getCompilerArgumentProviders().add(testProvider);

    assertEquals(
        Arrays.asList("-Xplugin:DatadogCompilerPlugin", "-Xlint:-processing"),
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
            "example.app=ALL-UNNAMED"),
        toList(testProvider.asArguments()));
  }

  private Path compileModule(
      String moduleName,
      List<Path> modulePath,
      String pkg,
      String className,
      String... extraDirectives)
      throws IOException {
    Path srcDir = tempDir.resolve("src-" + moduleName);
    Path pkgDir = srcDir.resolve(pkg);
    Path outDir = tempDir.resolve("out-" + moduleName);
    Files.createDirectories(pkgDir);
    Files.createDirectories(outDir);

    StringBuilder moduleInfo = new StringBuilder("module ").append(moduleName).append(" {\n");
    for (String directive : extraDirectives) {
      moduleInfo.append("  ").append(directive).append('\n');
    }
    moduleInfo.append("  exports ").append(pkg).append(";\n}\n");

    Path moduleInfoFile = srcDir.resolve("module-info.java");
    Path classFile = pkgDir.resolve(className + ".java");
    Files.write(moduleInfoFile, moduleInfo.toString().getBytes(StandardCharsets.UTF_8));
    Files.write(
        classFile,
        ("package " + pkg + "; public class " + className + " { public " + className + "() {} }\n")
            .getBytes(StandardCharsets.UTF_8));

    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "System JavaCompiler is required for JPMS unit tests");

    List<String> args = new ArrayList<>();
    args.add("-d");
    args.add(outDir.toAbsolutePath().toString());
    if (!modulePath.isEmpty()) {
      args.add("--module-path");
      StringBuilder mp = new StringBuilder();
      for (int i = 0; i < modulePath.size(); i++) {
        if (i > 0) {
          mp.append(File.pathSeparator);
        }
        mp.append(modulePath.get(i).toAbsolutePath());
      }
      args.add(mp.toString());
    }
    args.add(moduleInfoFile.toAbsolutePath().toString());
    args.add(classFile.toAbsolutePath().toString());

    int rc = compiler.run(null, null, null, args.toArray(new String[0]));
    assertEquals(0, rc, "Failed to compile test module " + moduleName);
    return outDir;
  }

  private static File createJar(
      File jarFile, boolean multiRelease, java.util.Map<String, byte[]> entries)
      throws IOException {
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    if (multiRelease) {
      manifest.getMainAttributes().putValue("Multi-Release", "true");
    }
    try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile), manifest)) {
      for (java.util.Map.Entry<String, byte[]> e : entries.entrySet()) {
        jos.putNextEntry(new JarEntry(e.getKey()));
        jos.write(e.getValue());
        jos.closeEntry();
      }
    }
    return jarFile;
  }

  private static List<String> toList(Iterable<String> iterable) {
    List<String> result = new ArrayList<>();
    for (String s : iterable) {
      result.add(s);
    }
    return result;
  }
}
