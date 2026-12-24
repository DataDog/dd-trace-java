package datadog.trace.api.civisibility;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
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
  void parseModuleInfoWithCommentsImportsAnnotationsStringsAndTextBlocks() {
    String source =
        "\uFEFF/* module fake.in.comment { requires nope; } */\n"
            + "// module also.fake {\n"
            + "import java.lang.Deprecated;\n"
            + "@Deprecated(since = \"1.0) \\\" { module fake }\", forRemoval = true)\n"
            + "@SuppressWarnings({\"\"\"\n"
            + "  module fake.textblock \\\" \\\"\"\"\n"
            + "  \"\"\", \"exports\"})\n"
            + "@Marker('x')\n"
            + "open\n"
            + "module com.example . module . open\n"
            + "{\n"
            + "    requires transitive;\n"
            + "    requires transitive.api;\n"
            + "    requires transitive com.example.dep;\n"
            + "    provides java.lang.Runnable with com.example.Impl;\n"
            + "}\n";

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.parseModuleInfoSource(source);
    assertNotNull(info);
    assertEquals("com.example.module.open", info.name);
    assertEquals(Arrays.asList("transitive", "transitive.api", "com.example.dep"), info.requires);
  }

  @Test
  void parseInvalidAndEdgeCaseModuleInfoSources() {
    assertNull(JavaModuleUtils.parseModuleInfoSource(null));
    assertNull(JavaModuleUtils.parseModuleInfoSource(""));
    assertNull(JavaModuleUtils.parseModuleInfoSource("package foo; class Bar {}"));
    assertNull(JavaModuleUtils.parseModuleInfoSource("module missing.brace"));
    assertNull(JavaModuleUtils.parseModuleInfoSource("module { }"));
    assertNull(JavaModuleUtils.parseModuleInfoSource("/* unclosed comment"));
    assertNull(JavaModuleUtils.parseModuleInfoSource("\"\"\"unclosed text block"));
    assertNull(JavaModuleUtils.readModuleInfoFromSource(tempDir.resolve("does-not-exist.java")));
  }

  @Test
  void parseModuleInfoClassAndFutureMajorVersionAndEdgeCases() throws IOException {
    byte[] validClass =
        buildModuleInfoClassBytes(
            65, "mod.dep", Arrays.asList("java.base", "mod.sub"), true, true, false);
    Path classFile = tempDir.resolve("module-info.class");
    Files.write(classFile, validClass);

    JavaModuleUtils.ModuleInfo info = JavaModuleUtils.readModuleInfoFromClassFile(classFile);
    assertNotNull(info);
    assertEquals("mod.dep", info.name);
    assertEquals(Arrays.asList("java.base", "mod.sub"), info.requires);

    // Future major version (e.g. JDK newer than Gradle daemon) is accepted
    byte[] futureBytes = validClass.clone();
    futureBytes[6] = 0;
    futureBytes[7] = 99;
    JavaModuleUtils.ModuleInfo futureInfo =
        JavaModuleUtils.parseModuleInfoClass(new ByteArrayInputStream(futureBytes));
    assertNotNull(futureInfo);
    assertEquals("mod.dep", futureInfo.name);
    assertEquals(Arrays.asList("java.base", "mod.sub"), futureInfo.requires);

    // Class without Module attribute returns null
    byte[] noModuleAttr =
        buildModuleInfoClassBytes(65, "mod.none", Collections.emptyList(), false, false, true);
    assertNull(JavaModuleUtils.parseModuleInfoClass(new ByteArrayInputStream(noModuleAttr)));

    // Invalid magic returns null
    assertNull(
        JavaModuleUtils.parseModuleInfoClass(
            new ByteArrayInputStream(new byte[] {0x00, 0x00, 0x00, 0x00})));

    // Unknown constant-pool tag returns null
    byte[] badTag =
        new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 65, 0, 2, 99};
    assertNull(JavaModuleUtils.parseModuleInfoClass(new ByteArrayInputStream(badTag)));

    // Truncated stream throws EOFException (caught by readModuleInfoFromClassFile)
    byte[] truncated = new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0};
    assertThrows(
        EOFException.class,
        () -> JavaModuleUtils.parseModuleInfoClass(new ByteArrayInputStream(truncated)));

    // Missing file returns null
    assertNull(JavaModuleUtils.readModuleInfoFromClassFile(tempDir.resolve("missing.class")));
  }

  @Test
  void readModuleInfoFromRegularAndMultiReleaseJars() throws IOException {
    byte[] regularBytes =
        buildModuleInfoClassBytes(61, "mod.regular", Collections.singletonList("java.base"));
    File regularJar =
        createJar(
            tempDir.resolve("regular.jar").toFile(),
            false,
            Collections.singletonMap("module-info.class", regularBytes));
    JavaModuleUtils.ModuleInfo regularInfo = JavaModuleUtils.readModuleInfoFromJar(regularJar, 17);
    assertNotNull(regularInfo);
    assertEquals("mod.regular", regularInfo.name);

    // Multi-release JAR with root + v11 + v17 + v21 selects highest eligible <= compiler version
    byte[] rootBytes =
        buildModuleInfoClassBytes(53, "mod.root", Collections.singletonList("java.base"));
    byte[] v11Bytes =
        buildModuleInfoClassBytes(55, "mod.v11", Collections.singletonList("java.base"));
    byte[] v17Bytes =
        buildModuleInfoClassBytes(61, "mod.v17", Collections.singletonList("java.base"));
    byte[] v21Bytes =
        buildModuleInfoClassBytes(65, "mod.v21", Collections.singletonList("java.base"));
    Map<String, byte[]> mrEntries = new LinkedHashMap<>();
    mrEntries.put("module-info.class", rootBytes);
    mrEntries.put("META-INF/versions/8/module-info.class", rootBytes);
    mrEntries.put("META-INF/versions/09/module-info.class", v11Bytes);
    mrEntries.put("META-INF/versions/11/module-info.class", v11Bytes);
    mrEntries.put("META-INF/versions/notanumber/module-info.class", v11Bytes);
    mrEntries.put("META-INF/versions/999999999999999/module-info.class", v11Bytes);
    mrEntries.put("META-INF/versions/17/module-info.class", v17Bytes);
    mrEntries.put("META-INF/versions/21/module-info.class", v21Bytes);
    File mrJar = createJar(tempDir.resolve("mr.jar").toFile(), true, mrEntries);

    JavaModuleUtils.ModuleInfo mrFor21 = JavaModuleUtils.readModuleInfoFromJar(mrJar, 21);
    assertNotNull(mrFor21);
    assertEquals("mod.v21", mrFor21.name);

    JavaModuleUtils.ModuleInfo mrFor17 = JavaModuleUtils.readModuleInfoFromJar(mrJar, 17);
    assertNotNull(mrFor17);
    assertEquals("mod.v17", mrFor17.name);

    // Falls back to root entry when no versioned descriptor is eligible
    JavaModuleUtils.ModuleInfo mrFor10 = JavaModuleUtils.readModuleInfoFromJar(mrJar, 10);
    assertNotNull(mrFor10);
    assertEquals("mod.root", mrFor10.name);

    JavaModuleUtils.ModuleInfo mrFor8 = JavaModuleUtils.readModuleInfoFromJar(mrJar, 8);
    assertNotNull(mrFor8);
    assertEquals("mod.root", mrFor8.name);

    // Multi-release JAR whose only descriptor is newer than the compiler is invisible (automatic)
    File futureOnlyJar =
        createJar(
            tempDir.resolve("future-only.jar").toFile(),
            true,
            Collections.singletonMap("META-INF/versions/21/module-info.class", v21Bytes));
    assertNull(JavaModuleUtils.readModuleInfoFromJar(futureOnlyJar, 17));
    JavaModuleUtils.ModuleInfo futureAt21 =
        JavaModuleUtils.readModuleInfoFromJar(futureOnlyJar, 21);
    assertNotNull(futureAt21);
    assertEquals("mod.v21", futureAt21.name);

    // Multi-release entries are ignored when Multi-Release manifest attribute is not true
    File nonMrFlagJar =
        createJar(
            tempDir.resolve("non-mr-flag.jar").toFile(),
            false,
            Collections.singletonMap("META-INF/versions/17/module-info.class", v17Bytes));
    assertNull(JavaModuleUtils.readModuleInfoFromJar(nonMrFlagJar, 17));

    File nonModularJar =
        createJar(
            tempDir.resolve("plain.jar").toFile(),
            false,
            Collections.singletonMap("dummy.txt", "hello".getBytes(StandardCharsets.UTF_8)));
    assertNull(JavaModuleUtils.readModuleInfoFromJar(nonModularJar, 17));

    // Missing / invalid JAR returns null (and <= 0 falls back to current JVM version)
    assertNull(JavaModuleUtils.readModuleInfoFromJar(tempDir.resolve("missing.jar").toFile(), -1));
  }

  @Test
  void parseJavaVersionAndJavaHomeReleaseHelpers() throws IOException {
    assertEquals(-1, JavaModuleUtils.parseJavaMajorVersion(null));
    assertEquals(-1, JavaModuleUtils.parseJavaMajorVersion(""));
    assertEquals(-1, JavaModuleUtils.parseJavaMajorVersion("abc"));
    assertEquals(-1, JavaModuleUtils.parseJavaMajorVersion("0"));
    assertEquals(-1, JavaModuleUtils.parseJavaMajorVersion("99999999999999999999"));
    assertEquals(8, JavaModuleUtils.parseJavaMajorVersion("1.8"));
    assertEquals(8, JavaModuleUtils.parseJavaMajorVersion("1.8.0_402"));
    assertEquals(11, JavaModuleUtils.parseJavaMajorVersion(" 11 "));
    assertEquals(17, JavaModuleUtils.parseJavaMajorVersion("17.0.21"));
    assertEquals(21, JavaModuleUtils.parseJavaMajorVersion("21-ea"));

    assertEquals(-1, JavaModuleUtils.readJavaMajorVersionFromJavaHome(null));
    assertEquals(
        -1, JavaModuleUtils.readJavaMajorVersionFromJavaHome(tempDir.resolve("no-jdk").toFile()));
    Path fakeJdk = tempDir.resolve("fake-jdk17");
    Files.createDirectories(fakeJdk);
    Files.write(
        fakeJdk.resolve("release"),
        "IMPLEMENTOR=\"Test\"\nJAVA_VERSION=\"17.0.21\"\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(17, JavaModuleUtils.readJavaMajorVersionFromJavaHome(fakeJdk.toFile()));

    Path unquotedJdk = tempDir.resolve("fake-jdk21");
    Files.createDirectories(unquotedJdk);
    Files.write(
        unquotedJdk.resolve("release"), "JAVA_VERSION=21\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(21, JavaModuleUtils.readJavaMajorVersionFromJavaHome(unquotedJdk.toFile()));

    Path noVersionJdk = tempDir.resolve("fake-jdk-empty");
    Files.createDirectories(noVersionJdk);
    Files.write(
        noVersionJdk.resolve("release"), "IMPLEMENTOR=\"Test\"\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(-1, JavaModuleUtils.readJavaMajorVersionFromJavaHome(noVersionJdk.toFile()));

    assertEquals(17, JavaModuleUtils.resolveEffectiveJavaVersion(21, 17));
    assertEquals(17, JavaModuleUtils.resolveEffectiveJavaVersion(17, 21));
    assertEquals(21, JavaModuleUtils.resolveEffectiveJavaVersion(21, -1));
    assertTrue(JavaModuleUtils.resolveEffectiveJavaVersion(-1, -1) > 0);
  }

  @Test
  void parseCompilerArgsCoversAllOptionForms() {
    JavaModuleUtils.ParsedCompilerArgs empty = JavaModuleUtils.parseCompilerArgs(null);
    assertTrue(empty.patchedModules.isEmpty());
    assertTrue(empty.explicitModulePath.isEmpty());
    assertTrue(empty.addedModules.isEmpty());
    assertTrue(empty.limitModules.isEmpty());
    assertTrue(empty.existingAllUnnamedReads.isEmpty());
    assertFalse(empty.addAllModulePath);
    assertEquals(-1, empty.releaseVersion);
    assertEquals(-1, empty.targetVersion);

    JavaModuleUtils.ParsedCompilerArgs parsed =
        JavaModuleUtils.parseCompilerArgs(
            Arrays.asList(
                "--patch-module",
                "mod.a=/src/a",
                "--patch-module=mod.b=/src/b",
                "--patch-module",
                "=ignored",
                "--module-path",
                "/mp1" + File.pathSeparator + File.pathSeparator + "/mp2",
                "-p",
                "/mp3",
                "--module-path=/mp4",
                "--add-modules",
                "mod.x, ALL-SYSTEM, mod.y",
                "--add-modules=ALL-MODULE-PATH",
                "--limit-modules",
                "java.base,mod.old",
                "--limit-modules=java.base, mod.keep",
                "--release",
                "17",
                "-target",
                "11",
                "--target=21",
                "--add-reads",
                "mod.a=ALL-UNNAMED",
                "--add-reads=mod.b=mod.other,ALL-UNNAMED",
                "--add-reads",
                "mod.c=mod.other",
                "--add-reads",
                "invalid"));

    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.a", "mod.b")), parsed.patchedModules);
    assertEquals(4, parsed.explicitModulePath.size());
    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.x", "mod.y")), parsed.addedModules);
    assertEquals(new LinkedHashSet<>(Arrays.asList("java.base", "mod.keep")), parsed.limitModules);
    assertTrue(parsed.addAllModulePath);
    assertEquals(17, parsed.releaseVersion);
    assertEquals(21, parsed.targetVersion);
    assertEquals(
        new LinkedHashSet<>(Arrays.asList("mod.a", "mod.b")), parsed.existingAllUnnamedReads);
  }

  @Test
  void resolveReturnsEmptyForClasspathCompilation() throws IOException {
    Path mainOut = writeCompiledModule("mod.main");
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
    Path modC = writeCompiledModule("mod.c");
    Path modB = writeCompiledModule("mod.b", "mod.c");
    Path modUnused = writeCompiledModule("mod.unused");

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
            Arrays.asList(null, tempDir.resolve("nonexistent").toFile(), modASource.toFile()),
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
    Path modC = writeCompiledModule("mod.c");
    Path modB = writeCompiledModule("mod.b", "mod.c");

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
  void resolveUnnamedCompilationWithExplicitAddModulesAndAllModulePath() throws IOException {
    Path modC = writeCompiledModule("mod.c");
    Path modB = writeCompiledModule("mod.b", "mod.c");
    Path modUnused = writeCompiledModule("mod.unused");
    String modulePath =
        modB.toAbsolutePath()
            + File.pathSeparator
            + modC.toAbsolutePath()
            + File.pathSeparator
            + modUnused.toAbsolutePath();

    // Unnamed compilation activating mod.b via --add-modules resolves mod.b and transitive mod.c
    Set<String> explicitAddModules =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            true,
            Arrays.asList("--module-path", modulePath, "--add-modules", "mod.b"));
    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.b", "mod.c")), explicitAddModules);

    // Existing --add-reads for an added module is not duplicated
    Set<String> dedupedAddModules =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path=" + modulePath,
                "--add-modules=mod.b",
                "--add-reads",
                "mod.b=ALL-UNNAMED"));
    assertEquals(Collections.singleton("mod.c"), dedupedAddModules);

    // --add-modules ALL-MODULE-PATH activates all explicit modules on --module-path
    Set<String> allModulePath =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList("-p", modulePath, "--add-modules", "ALL-MODULE-PATH"));
    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.b", "mod.c", "mod.unused")), allModulePath);

    // --add-modules for JDK/absent modules or without --module-path yields no reads
    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.singletonList(modB.toFile()),
            true,
            Arrays.asList("--add-modules", "mod.b")));
    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList("--module-path", modulePath, "--add-modules", "java.sql")));
  }

  @Test
  void resolveRespectsInferModulePathFalseAndModuleDirContainersAndAddStringArgs()
      throws IOException {
    Path modC = writeCompiledModule("mod.c");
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

    // Explicit --module-path pointing to a directory containing modular JARs + missing path entry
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
            Arrays.asList(
                "--module-path="
                    + tempDir.resolve("absent-dir")
                    + File.pathSeparator
                    + moduleJarDir.toAbsolutePath()));
    assertEquals(new LinkedHashSet<>(Arrays.asList("mod.a", "mod.c")), fromModuleDirContainer);

    // Non-String CharSequence entries (e.g., Groovy GString) convert cleanly via toString()
    List<String> collected = new ArrayList<>();
    JavaModuleUtils.addStringArguments(collected, null);
    JavaModuleUtils.addStringArguments(
        collected, Arrays.asList(new StringBuilder("--patch-module"), null, "mod.a=src"));
    assertEquals(Arrays.asList("--patch-module", "mod.a=src"), collected);
  }

  @Test
  void resolveRespectsMultiReleaseCompilerVersionAndLimitModules() throws IOException {
    // 1. Multi-release JAR with descriptor newer than compiler (META-INF/versions/21/)
    byte[] v21Bytes =
        buildModuleInfoClassBytes(65, "example.future", Collections.singletonList("java.base"));
    File futureJar =
        createJar(
            tempDir.resolve("example-lib.jar").toFile(),
            true,
            Collections.singletonMap("META-INF/versions/21/module-info.class", v21Bytes));

    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path", futureJar.getAbsolutePath(), "--add-modules", "ALL-MODULE-PATH"),
            17));

    assertEquals(
        Collections.singleton("example.future"),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path", futureJar.getAbsolutePath(), "--add-modules", "ALL-MODULE-PATH"),
            21));

    // --release and -target in compiler args override compilerJavaVersion
    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--release",
                "17",
                "--module-path",
                futureJar.getAbsolutePath(),
                "--add-modules",
                "ALL-MODULE-PATH"),
            21));
    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "-target",
                "17",
                "--module-path",
                futureJar.getAbsolutePath(),
                "--add-modules",
                "ALL-MODULE-PATH"),
            21));

    // 2. --limit-modules restricts ALL-MODULE-PATH to limit roots + their transitive deps
    Path modTrans = writeCompiledModule("example.trans");
    Path modDep = writeCompiledModule("example.dep", "example.trans");
    Path modOtherTrans = writeCompiledModule("example.other.trans");
    Path modOther = writeCompiledModule("example.other", "example.other.trans");
    String modulePath =
        modDep.toAbsolutePath()
            + File.pathSeparator
            + modTrans.toAbsolutePath()
            + File.pathSeparator
            + modOther.toAbsolutePath()
            + File.pathSeparator
            + modOtherTrans.toAbsolutePath();

    Set<String> limitedAll =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path",
                modulePath,
                "--add-modules",
                "ALL-MODULE-PATH",
                "--limit-modules",
                "java.base,example.dep"),
            17);
    assertEquals(new LinkedHashSet<>(Arrays.asList("example.dep", "example.trans")), limitedAll);

    // --limit-modules java.base hides all module-path modules from ALL-MODULE-PATH
    assertEquals(
        Collections.emptySet(),
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path",
                modulePath,
                "--add-modules",
                "ALL-MODULE-PATH",
                "--limit-modules",
                "java.base"),
            17));

    // Explicit --add-modules root outside --limit-modules is included, without unobservable deps
    Set<String> limitedWithExplicitRoot =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.emptyList(),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path",
                modulePath,
                "--add-modules",
                "example.other",
                "--limit-modules",
                "java.base,example.dep"),
            17);
    assertEquals(Collections.singleton("example.other"), limitedWithExplicitRoot);

    // 3. --limit-modules naming the module compiled from source keeps its required closure
    Path appSource = tempDir.resolve("src-example-app/module-info.java");
    Files.createDirectories(appSource.getParent());
    Files.write(
        appSource,
        "module example.app { requires example.dep; }\n".getBytes(StandardCharsets.UTF_8));

    Set<String> limitedSourceRoot =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(appSource.toFile()),
            Arrays.asList(
                modDep.toFile(), modTrans.toFile(), modOther.toFile(), modOtherTrans.toFile()),
            true,
            Arrays.asList("--limit-modules", "java.base,example.app"),
            17);
    assertEquals(
        new LinkedHashSet<>(Arrays.asList("example.app", "example.dep", "example.trans")),
        limitedSourceRoot);

    // Source descriptor takes precedence over a stale precompiled module of the same name
    Path staleApp = writeCompiledModule("example.app");
    Set<String> limitedSourceOverridesPrecompiled =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(appSource.toFile()),
            Collections.emptyList(),
            false,
            Arrays.asList(
                "--module-path",
                staleApp.toAbsolutePath() + File.pathSeparator + modulePath,
                "--limit-modules",
                "java.base,example.app"),
            17);
    assertEquals(
        new LinkedHashSet<>(Arrays.asList("example.app", "example.dep", "example.trans")),
        limitedSourceOverridesPrecompiled);

    // When --limit-modules excludes both the source module and its dependencies, deps are omitted
    Set<String> limitedExcludingSourceRoot =
        JavaModuleUtils.resolveModulesRequiringUnnamedRead(
            Collections.singletonList(appSource.toFile()),
            Arrays.asList(modDep.toFile(), modTrans.toFile()),
            true,
            Arrays.asList("--limit-modules", "java.base"),
            17);
    assertEquals(Collections.singleton("example.app"), limitedExcludingSourceRoot);
  }

  private Path writeCompiledModule(String moduleName, String... requires) throws IOException {
    Path outDir = tempDir.resolve("out-" + moduleName);
    Files.createDirectories(outDir);
    List<String> reqs = new ArrayList<>();
    reqs.add("java.base");
    reqs.addAll(Arrays.asList(requires));
    Files.write(
        outDir.resolve("module-info.class"), buildModuleInfoClassBytes(61, moduleName, reqs));
    return outDir;
  }

  private static byte[] buildModuleInfoClassBytes(
      int majorVersion, String moduleName, List<String> requires) throws IOException {
    return buildModuleInfoClassBytes(majorVersion, moduleName, requires, false, false, false);
  }

  private static byte[] buildModuleInfoClassBytes(
      int majorVersion,
      String moduleName,
      List<String> requires,
      boolean includeExtraCpTags,
      boolean includeFieldAndOtherAttr,
      boolean omitModuleAttr)
      throws IOException {
    // Build a valid JVMS §4.7.25 module-info.class byte array (Java 8 compatible, no javac needed)
    List<byte[]> cpEntries = new ArrayList<>();
    // Index 1: Utf8 "module-info"
    int thisUtf8 = addUtf8(cpEntries, "module-info");
    // Index 2: Class -> thisUtf8
    int thisClass = addFixedCp(cpEntries, 7, new byte[] {(byte) (thisUtf8 >> 8), (byte) thisUtf8});
    int modAttrName = addUtf8(cpEntries, "Module");
    int modNameUtf8 = addUtf8(cpEntries, moduleName);
    int modNameIdx =
        addFixedCp(cpEntries, 19, new byte[] {(byte) (modNameUtf8 >> 8), (byte) modNameUtf8});
    List<Integer> reqIndices = new ArrayList<>();
    for (String req : requires) {
      int u = addUtf8(cpEntries, req);
      reqIndices.add(addFixedCp(cpEntries, 19, new byte[] {(byte) (u >> 8), (byte) u}));
    }
    int dummyAttrName = addUtf8(cpEntries, "DummyAttr");
    int fieldNameIdx = addUtf8(cpEntries, "f");
    int fieldDescIdx = addUtf8(cpEntries, "I");

    if (includeExtraCpTags) {
      // Tag 3 (Integer, 4 bytes)
      addFixedCp(cpEntries, 3, new byte[] {0, 0, 0, 1});
      // Tag 5 (Long, 8 bytes -> consumes 2 constant pool slots)
      addFixedCp(cpEntries, 5, new byte[] {0, 0, 0, 0, 0, 0, 0, 2});
      cpEntries.add(null);
      // Tag 15 (MethodHandle, 3 bytes)
      addFixedCp(cpEntries, 15, new byte[] {1, 0, 1});
    }

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(baos);
    dos.writeInt(0xCAFEBABE);
    dos.writeShort(0);
    dos.writeShort(majorVersion);
    dos.writeShort(cpEntries.size() + 1);
    for (byte[] entry : cpEntries) {
      if (entry != null) {
        dos.write(entry);
      }
    }
    dos.writeShort(0x8000); // ACC_MODULE
    dos.writeShort(thisClass);
    dos.writeShort(0); // super_class
    dos.writeShort(0); // interfaces_count

    if (includeFieldAndOtherAttr) {
      dos.writeShort(1); // fields_count
      dos.writeShort(0);
      dos.writeShort(fieldNameIdx);
      dos.writeShort(fieldDescIdx);
      dos.writeShort(1); // field attr count
      dos.writeShort(dummyAttrName);
      dos.writeInt(2);
      dos.writeShort(0);
    } else {
      dos.writeShort(0); // fields_count
    }
    dos.writeShort(0); // methods_count

    int classAttrs = (includeFieldAndOtherAttr ? 1 : 0) + (omitModuleAttr ? 0 : 1);
    dos.writeShort(classAttrs);
    if (includeFieldAndOtherAttr) {
      dos.writeShort(dummyAttrName);
      dos.writeInt(2);
      dos.writeShort(0);
    }
    if (!omitModuleAttr) {
      ByteArrayOutputStream modAttr = new ByteArrayOutputStream();
      DataOutputStream mdos = new DataOutputStream(modAttr);
      mdos.writeShort(modNameIdx);
      mdos.writeShort(0); // module_flags
      mdos.writeShort(0); // module_version_index
      mdos.writeShort(reqIndices.size());
      for (int reqIdx : reqIndices) {
        mdos.writeShort(reqIdx);
        mdos.writeShort(0); // requires_flags
        mdos.writeShort(0); // requires_version_index
      }
      mdos.writeShort(0); // exports
      mdos.writeShort(0); // opens
      mdos.writeShort(0); // uses
      mdos.writeShort(0); // provides
      byte[] modAttrBytes = modAttr.toByteArray();
      dos.writeShort(modAttrName);
      dos.writeInt(modAttrBytes.length);
      dos.write(modAttrBytes);
    }
    dos.flush();
    return baos.toByteArray();
  }

  private static int addUtf8(List<byte[]> cpEntries, String value) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    DataOutputStream dos = new DataOutputStream(baos);
    dos.writeByte(1);
    dos.writeUTF(value);
    cpEntries.add(baos.toByteArray());
    return cpEntries.size();
  }

  private static int addFixedCp(List<byte[]> cpEntries, int tag, byte[] payload) {
    byte[] entry = new byte[1 + payload.length];
    entry[0] = (byte) tag;
    System.arraycopy(payload, 0, entry, 1, payload.length);
    cpEntries.add(entry);
    return cpEntries.size();
  }

  private static File createJar(File jarFile, boolean multiRelease, Map<String, byte[]> entries)
      throws IOException {
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    if (multiRelease) {
      manifest.getMainAttributes().putValue("Multi-Release", "true");
    }
    try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile), manifest)) {
      for (Map.Entry<String, byte[]> e : entries.entrySet()) {
        jos.putNextEntry(new JarEntry(e.getKey()));
        jos.write(e.getValue());
        jos.closeEntry();
      }
    }
    return jarFile;
  }
}
