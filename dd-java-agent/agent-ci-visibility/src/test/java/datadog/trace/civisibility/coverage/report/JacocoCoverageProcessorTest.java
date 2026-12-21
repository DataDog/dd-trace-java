package datadog.trace.civisibility.coverage.report;

import static datadog.trace.civisibility.TestUtils.bitset;
import static datadog.trace.civisibility.TestUtils.readFully;
import static datadog.trace.civisibility.TestUtils.readResource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.TestReport;
import datadog.trace.api.civisibility.domain.BuildModuleLayout;
import datadog.trace.api.civisibility.domain.SourceSet;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.coverage.line.LineCoverageStore;
import datadog.trace.civisibility.domain.buildsystem.ModuleSignalRouter;
import datadog.trace.civisibility.ipc.ModuleCoverageDataJacoco;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.source.index.PackageResolverImpl;
import datadog.trace.civisibility.source.index.RepoIndex;
import datadog.trace.civisibility.source.index.RepoIndexProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfoStore;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.IRuntime;
import org.jacoco.core.runtime.LoggerRuntime;
import org.jacoco.core.runtime.RuntimeData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compiles real classes, runs them under JaCoCo, and checks the coverage report that the session
 * uploads.
 */
class JacocoCoverageProcessorTest {

  private static final String SHARED_A =
      "package com.example;\n"
          + "\n"
          + "public class Shared {\n"
          + "  public static String hello() {\n"
          + "    return \"A\";\n"
          + "  }\n"
          + "}\n";

  private static final String SHARED_B =
      "package com.example;\n"
          + "\n"
          + "public class Shared {\n"
          + "  public static String hello() {\n"
          + "    return \"B\";\n"
          + "  }\n"
          + "\n"
          + "  public static int extra(int x) {\n"
          + "    if (x > 0) {\n"
          + "      return 1;\n"
          + "    }\n"
          + "    return 2;\n"
          + "  }\n"
          + "}\n";

  private static final String UTIL =
      "package com.example;\n"
          + "\n"
          + "public class Util {\n"
          + "  public static int one() {\n"
          + "    return 1;\n"
          + "  }\n"
          + "\n"
          + "  public static int two() {\n"
          + "    return 2;\n"
          + "  }\n"
          + "}\n";

  private static final String BRANCHES =
      "package com.example;\n"
          + "\n"
          + "public class Branches {\n"
          + "  public static int uncoveredBranch(int x) {\n"
          + "    if (x > 0) {\n"
          + "      return 1;\n"
          + "    }\n"
          + "    return 0;\n"
          + "  }\n"
          + "\n"
          + "  public static int partialBranch(int x) {\n"
          + "    if (x > 0) {\n"
          + "      return 1;\n"
          + "    }\n"
          + "    return 0;\n"
          + "  }\n"
          + "\n"
          + "  public static int fullBranch(int x) {\n"
          + "    if (x > 0) {\n"
          + "      return 1;\n"
          + "    }\n"
          + "    return 0;\n"
          + "  }\n"
          + "\n"
          + "  public static int untouchedPartialBranch(int x) {\n"
          + "    if (x > 0) {\n"
          + "      return 1;\n"
          + "    }\n"
          + "    return 0;\n"
          + "  }\n"
          + "}\n";

  private static final String PARTIAL_INSTRUCTION =
      "package com.example;\n"
          + "\n"
          + "public class PartialInstruction {\n"
          + "  public static Runnable create() {\n"
          + "    Runnable r = () -> System.getProperty(\"unused\");\n"
          + "    return r;\n"
          + "  }\n"
          + "}\n";

  private static final String WITH_CONSTRUCTOR =
      "package com.example;\n"
          + "\n"
          + "public class WithConstructor {\n"
          + "  private final int value;\n"
          + "\n"
          + "  public WithConstructor() {\n"
          + "    this.value = 42;\n"
          + "  }\n"
          + "\n"
          + "  public int compute() {\n"
          + "    return value;\n"
          + "  }\n"
          + "\n"
          + "  public static int helper() {\n"
          + "    return 1;\n"
          + "  }\n"
          + "}\n";

  @TempDir Path repoRoot;

  private final ModuleSignalRouter moduleSignalRouter = new ModuleSignalRouter();
  private final List<String> uploadedFormats = new ArrayList<>();
  private final List<String> uploadedReports = new ArrayList<>();
  private final AtomicLong moduleIds = new AtomicLong(1);
  private Path dumpDir;
  private JacocoCoverageProcessor.Factory factory;

  @BeforeEach
  void setUp() throws IOException {
    assumeTrue(ToolProvider.getSystemJavaCompiler() != null, "tests need a JDK");

    dumpDir = Files.createTempDirectory("coverage-dump");
    Config config = mock(Config.class);
    when(config.getCiVisibilityCodeCoverageReportDumpDir()).thenReturn(dumpDir.toString());

    RepoIndex repoIndex = mock(RepoIndex.class);
    when(repoIndex.getSourcePaths(anyString())).thenReturn(Collections.emptyList());
    RepoIndexProvider repoIndexProvider = () -> repoIndex;

    CoverageReportUploader uploader = mock(CoverageReportUploader.class);
    doAnswer(
            invocation -> {
              uploadedFormats.add(invocation.getArgument(0));
              uploadedReports.add(readFully(invocation.getArgument(1)));
              return null;
            })
        .when(uploader)
        .upload(anyString(), any(InputStream.class));

    factory =
        new JacocoCoverageProcessor.Factory(
            config,
            repoIndexProvider,
            uploader,
            repoRoot.toRealPath().toString(),
            moduleSignalRouter,
            new PackageResolverImpl(FileSystems.getDefault()));
  }

  @Test
  void sameClassNameInTwoModulesGivesOneReportWithBothFiles() throws Exception {
    Module a = module("module-a").source("com/example/Shared.java", SHARED_A).compile();
    Module b = module("module-b").source("com/example/Shared.java", SHARED_B).compile();

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleA = moduleCoverage(session, a, noSkipping());
    JacocoCoverageProcessor moduleB = moduleCoverage(session, b, noSkipping());

    a.run(moduleA, "com.example.Shared", "hello");
    b.run(moduleB, "com.example.Shared", "hello");
    b.run(moduleB, "com.example.Shared", "extra", 1);

    assertEquals(50L, moduleA.processCoverageData()); // 1 of 2 lines
    assertEquals(40L, moduleB.processCoverageData()); // 2 of 5 lines (line 9 is partly covered)
    assertEquals(43L, session.processCoverageData()); // 3 of 7 lines (line 9 is partly covered)

    String expectedReport = expectedReport("same-class-in-two-modules.lcov");
    assertEquals(Collections.singletonList("lcov"), uploadedFormats);
    assertEquals(Collections.singletonList(expectedReport), uploadedReports);

    // the debug dump has one group per module and the uploaded LCOV
    Path sessionDump = dumpDir.resolve("session-0").resolve("aggregated");
    String xml = new String(Files.readAllBytes(sessionDump.resolve("jacoco.xml")), "UTF-8");
    assertTrue(xml.contains("<group name=\"module-a/target/classes\">"), xml);
    assertTrue(xml.contains("<group name=\"module-b/target/classes\">"), xml);
    assertEquals(
        expectedReport, new String(Files.readAllBytes(sessionDump.resolve("lcov.info")), "UTF-8"));
  }

  @Test
  void sameSourceInTwoModulesIsMergedAndCountedOnce() throws Exception {
    // one source folder compiled into two modules, with different debug flags so that the class
    // bytes (and JaCoCo class IDs) differ: each module records its own hits
    Path sharedSources = repoRoot.resolve("shared/src/main/java");
    write(sharedSources.resolve("com/example/Util.java"), UTIL);
    Module c = module("module-c").sourceRoot(sharedSources).compile("-g");
    Module d = module("module-d").sourceRoot(sharedSources).compile("-g:source,lines");

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleC = moduleCoverage(session, c, noSkipping());
    JacocoCoverageProcessor moduleD = moduleCoverage(session, d, noSkipping());

    c.run(moduleC, "com.example.Util", "one");
    d.run(moduleD, "com.example.Util", "two");

    assertEquals(67L, session.processCoverageData()); // 2 of 3 lines, not 2 of 6
    assertEquals(
        Collections.singletonList(expectedReport("same-source-in-two-modules.lcov")),
        uploadedReports);
  }

  @Test
  void javaFileOutsideItsPackageFolderIsLeftOutButCounted() throws Exception {
    // javac allows it, but the tracer's package resolver only trusts a Java package declaration
    // that matches the folder (Kotlin/Scala files outside their package folder are resolved, see
    // ModuleSourceResolverTest), so the file is left out rather than given a guessed path
    Module e = module("module-e").source("Misplaced.java", misplaced("com.example")).compile();

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleE = moduleCoverage(session, e, noSkipping());
    e.run(moduleE, "com.example.Misplaced", "run");

    // lines 5 and 6 (the void method's return) run, the constructor on line 3 does not
    assertEquals(67L, moduleE.processCoverageData());
    assertEquals(67L, session.processCoverageData());
    assertTrue(uploadedReports.isEmpty());
  }

  @Test
  void sourcesOutsideTheModuleSourceRootsAreLeftOutButCounted() throws Exception {
    // a generated source: compiled into the module, but not in its declared source roots
    Module f = module("module-f").source("com/example/Shared.java", SHARED_A);
    Path generated = repoRoot.resolve("module-f/target/generated-sources/com/example/Gen.java");
    write(
        generated,
        "package com.example;\n\npublic class Gen {\n  public static void run() {}\n}\n");
    f.extraSources.add(generated);
    f.compile();

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleF = moduleCoverage(session, f, noSkipping());
    f.run(moduleF, "com.example.Shared", "hello");
    f.run(moduleF, "com.example.Gen", "run");

    // 1 of 2 lines in Shared, 1 of 2 in Gen (its constructor is not run)
    assertEquals(50L, session.processCoverageData());
    assertEquals(
        Collections.singletonList(expectedReport("sources-outside-module-source-roots.lcov")),
        uploadedReports);
  }

  @Test
  void ambiguousFileOutsideItsPackageFolderIsLeftOut() throws Exception {
    Module g = module("module-g").source("one/Misplaced.java", misplaced("com.example")).compile();
    // a second file with the same name and package in the module's source roots
    write(g.sourceRoot.resolve("two/Misplaced.java"), misplaced("com.example"));

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleG = moduleCoverage(session, g, noSkipping());
    g.run(moduleG, "com.example.Misplaced", "run");

    assertNotNull(session.processCoverageData());
    // nothing could be resolved, so nothing is uploaded rather than a wrong path
    assertTrue(uploadedReports.isEmpty());
  }

  @Test
  void nameClashInsideOneModuleSkipsTheClassInsteadOfDroppingTheReport() throws Exception {
    Module h = module("module-h").source("com/example/Util.java", UTIL).compile();
    // a second classes folder of the same module with a different com/example/Shared
    Module h2 = module("module-h2").source("com/example/Shared.java", SHARED_A).compile();
    Module h3 = module("module-h3").source("com/example/Shared.java", SHARED_B).compile();

    BuildModuleLayout layout =
        new BuildModuleLayout(
            Collections.singletonList(
                new SourceSet(
                    SourceSet.Type.CODE,
                    Arrays.asList(
                        h.sourceRoot.toFile(), h2.sourceRoot.toFile(), h3.sourceRoot.toFile()),
                    Arrays.asList(
                        h.classesDir.toFile(), h2.classesDir.toFile(), h3.classesDir.toFile()))));

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    long moduleId = moduleIds.getAndIncrement();
    JacocoCoverageProcessor module =
        factory.moduleCoverage(moduleId, layout, noSkipping(), session);
    h.run(moduleId, "com.example.Util", "one");
    h2.run(moduleId, "com.example.Shared", "hello");
    h3.run(moduleId, "com.example.Shared", "hello");

    // 1 of 3 lines in Util + 1 of 2 lines in the kept copy of Shared (clashing copy is skipped)
    assertEquals(40L, module.processCoverageData());
    assertEquals(40L, session.processCoverageData());
    assertEquals(1, uploadedReports.size());
    String report = uploadedReports.get(0);
    assertTrue(report.contains("SF:module-h/src/main/java/com/example/Util.java\n"), report);
    // both h2 and h3 declare com/example/Shared.java, so the ambiguous source is left out of LCOV
    assertFalse(report.contains("/com/example/Shared.java\n"), report);
  }

  @Test
  void skippedTestsCoverageIsAddedToTheRightCopy() throws Exception {
    Module a = module("module-a").source("com/example/Shared.java", SHARED_A).compile();
    Module b = module("module-b").source("com/example/Shared.java", SHARED_B).compile();

    ExecutionSettings skipping = mock(ExecutionSettings.class);
    when(skipping.isTestSkippingEnabled()).thenReturn(true);
    when(skipping.getSkippableTestsCoverage())
        .thenReturn(
            Collections.singletonMap("module-b/src/main/java/com/example/Shared.java", bitset(12)));

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleA = moduleCoverage(session, a, skipping);
    JacocoCoverageProcessor moduleB = moduleCoverage(session, b, skipping);

    a.run(moduleA, "com.example.Shared", "hello");
    b.run(moduleB, "com.example.Shared", "hello");
    b.run(moduleB, "com.example.Shared", "extra", 1);

    assertEquals(57L, session.processCoverageData()); // 4 of 7 lines (line 9 is partly covered)
    assertEquals(
        Collections.singletonList(expectedReport("skipped-tests-coverage.lcov")), uploadedReports);
  }

  @Test
  void classesWithoutSourceFileNameAreCountedInCoveragePercentage() throws Exception {
    // javac -g:lines keeps LineNumberTable without a SourceFile attribute
    Module a = module("module-a").source("com/example/Shared.java", SHARED_A).compile("-g:lines");

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleA = moduleCoverage(session, a, noSkipping());
    a.run(moduleA, "com.example.Shared", "hello");

    // 1 of 2 lines in Shared (hello ran, default constructor did not)
    assertEquals(50L, moduleA.processCoverageData());
    assertEquals(50L, session.processCoverageData());
    assertTrue(uploadedReports.isEmpty());
  }

  @Test
  void skippedTestsCoverageDropsUnknownBranchesOnBackfilledLines() throws Exception {
    Module a = module("module-a").source("com/example/Branches.java", BRANCHES).compile();

    // ITR backfills:
    // - line 5 (uncoveredBranch: 0/2 local branches -> dropped)
    // - line 12 (partialBranch: 1/2 local branches -> dropped)
    // - line 19 (fullBranch: 2/2 local branches -> kept)
    // Line 26 (untouchedPartialBranch: 1/2 local branches) is NOT backfilled -> kept.
    ExecutionSettings skipping = mock(ExecutionSettings.class);
    when(skipping.isTestSkippingEnabled()).thenReturn(true);
    when(skipping.getSkippableTestsCoverage())
        .thenReturn(
            Collections.singletonMap(
                "module-a/src/main/java/com/example/Branches.java", bitset(5, 6, 12, 19)));

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleA = moduleCoverage(session, a, skipping);

    a.run(moduleA, "com.example.Branches", "partialBranch", 1);
    a.run(moduleA, "com.example.Branches", "fullBranch", 1);
    a.run(moduleA, "com.example.Branches", "fullBranch", -1);
    a.run(moduleA, "com.example.Branches", "untouchedPartialBranch", 1);

    assertEquals(62L, session.processCoverageData()); // 8 of 13 lines (line 26 is partly covered)
    assertEquals(1, uploadedReports.size());
    String report = uploadedReports.get(0);
    assertFalse(report.contains("BRDA:5,"), report);
    assertFalse(report.contains("BRDA:12,"), report);
    assertTrue(report.contains("BRDA:19,0,0,1\nBRDA:19,0,1,1\n"), report);
    assertTrue(report.contains("BRDA:26,0,0,1\nBRDA:26,0,1,0\n"), report);
    assertTrue(report.contains("BRF:4\nBRH:3\n"), report);
    assertTrue(report.contains("DA:5,1\n"), report);
    assertTrue(report.contains("DA:12,1\n"), report);
    assertTrue(report.contains("DA:19,1\n"), report);
    assertTrue(report.contains("DA:26,1\n"), report);
  }

  @Test
  void partlyCoveredBranchLineIsExcludedFromPercentageAndMarkedInReport() throws Exception {
    Module a = module("module-a").source("com/example/Shared.java", SHARED_B).compile();

    // Taking only one branch leaves line 9 ("if (x > 0)") partly covered:
    // 5 executable lines (3, 5, 9, 10, 12), only line 10 is fully covered -> 1/5 = 20%
    JacocoCoverageProcessor partialSession = factory.sessionCoverage(0);
    JacocoCoverageProcessor partialModule = moduleCoverage(partialSession, a, noSkipping());
    a.run(partialModule, "com.example.Shared", "extra", 1);

    assertEquals(20L, partialModule.processCoverageData());
    assertEquals(20L, partialSession.processCoverageData());
    assertEquals(1, uploadedReports.size());
    String partialReport = uploadedReports.get(0);
    assertTrue(partialReport.contains("BRDA:9,0,0,1\nBRDA:9,0,1,0\n"), partialReport);
    assertTrue(partialReport.contains("DA:9,1\n"), partialReport);

    // Taking both branches makes line 9 fully covered as well (lines 9, 10, 12 -> 3/5 = 60%)
    uploadedReports.clear();
    JacocoCoverageProcessor fullSession = factory.sessionCoverage(1);
    JacocoCoverageProcessor fullModule = moduleCoverage(fullSession, a, noSkipping());
    a.run(fullModule, "com.example.Shared", "extra", 1);
    a.run(fullModule, "com.example.Shared", "extra", -1);

    assertEquals(60L, fullModule.processCoverageData());
    assertEquals(60L, fullSession.processCoverageData());
    assertEquals(1, uploadedReports.size());
    String fullReport = uploadedReports.get(0);
    assertTrue(fullReport.contains("BRDA:9,0,0,1\nBRDA:9,0,1,1\n"), fullReport);
    assertTrue(fullReport.contains("DA:9,1\n"), fullReport);
  }

  @Test
  void partlyCoveredInstructionLineIsExcludedFromPercentageAndMarkedInReport() throws Exception {
    Module a =
        module("module-a")
            .source("com/example/PartialInstruction.java", PARTIAL_INSTRUCTION)
            .compile();

    // Line 5 defines an uninvoked lambda, so JaCoCo marks it partly covered without branches:
    // 3 executable lines (3, 5, 6), 1 fully covered (6) -> 33% (would be 2/3 = 67% if line 5
    // counted)
    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor module = moduleCoverage(session, a, noSkipping());
    a.run(module, "com.example.PartialInstruction", "create");

    assertEquals(33L, module.processCoverageData());
    assertEquals(33L, session.processCoverageData());
    assertEquals(1, uploadedReports.size());
    String report = uploadedReports.get(0);
    assertTrue(report.contains("BRDA:5,e1,0,1\nBRDA:5,e1,1,0\n"), report);
    assertTrue(report.contains("BRF:2\nBRH:1\n"), report);
    assertTrue(report.contains("DA:5,1\n"), report);
    assertTrue(report.contains("LH:2\nLF:3\n"), report);
  }

  @Test
  void skippedTestWithExcludeConstructorsBackfillsConstructorLinesForExercisedClass()
      throws Exception {
    Module a =
        module("module-a").source("com/example/WithConstructor.java", WITH_CONSTRUCTOR).compile();
    String repoPath = "module-a/src/main/java/com/example/WithConstructor.java";

    // Simulate a previous run of Test 1 with excludeConstructors=true: Test 1 is the only test
    // that instantiates WithConstructor (covering constructor lines 6-8) and exercises compute()
    // (line 11).
    BitSet skippedTestLines =
        a.collectPerTestLineCoverage("com.example.WithConstructor", repoPath, true);
    assertTrue(skippedTestLines.get(7), "Constructor body line must be preserved for ITR backfill");
    assertTrue(skippedTestLines.get(11), "Exercised method line must be recorded");

    // In the current run, ITR skips Test 1 and backfills its line history while Test 2 only runs
    // static helper() (line 15), never invoking the constructor.
    ExecutionSettings skipping = mock(ExecutionSettings.class);
    when(skipping.isTestSkippingEnabled()).thenReturn(true);
    when(skipping.getSkippableTestsCoverage())
        .thenReturn(Collections.singletonMap(repoPath, skippedTestLines));

    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    JacocoCoverageProcessor moduleA = moduleCoverage(session, a, skipping);
    a.run(moduleA, "com.example.WithConstructor", "helper");

    // All 5 executable lines (6, 7, 8, 11, 15) must be covered in both module and session reports.
    assertEquals(100L, moduleA.processCoverageData());
    assertEquals(100L, session.processCoverageData());
    assertEquals(1, uploadedReports.size());
    String report = uploadedReports.get(0);
    assertTrue(report.contains("DA:6,1\n"), report);
    assertTrue(report.contains("DA:7,1\n"), report);
    assertTrue(report.contains("DA:8,1\n"), report);
    assertTrue(report.contains("DA:11,1\n"), report);
    assertTrue(report.contains("DA:15,1\n"), report);
  }

  @Test
  void noCoverageDataGivesNoReport() throws Exception {
    Module a = module("module-a").source("com/example/Shared.java", SHARED_A).compile();
    JacocoCoverageProcessor session = factory.sessionCoverage(0);
    moduleCoverage(session, a, noSkipping());

    assertEquals(null, session.processCoverageData());
    assertTrue(uploadedReports.isEmpty());
    assertFalse(Files.exists(dumpDir.resolve("session-0")));
  }

  private static String misplaced(String packageName) {
    return "package "
        + packageName
        + ";\n"
        + "\n"
        + "public class Misplaced {\n"
        + "  public static void run() {\n"
        + "    System.getProperty(\"x\");\n"
        + "  }\n"
        + "}\n";
  }

  private static ExecutionSettings noSkipping() {
    ExecutionSettings executionSettings = mock(ExecutionSettings.class);
    when(executionSettings.isTestSkippingEnabled()).thenReturn(false);
    return executionSettings;
  }

  private JacocoCoverageProcessor moduleCoverage(
      JacocoCoverageProcessor session, Module module, ExecutionSettings executionSettings) {
    module.moduleId = moduleIds.getAndIncrement();
    BuildModuleLayout layout =
        new BuildModuleLayout(
            Arrays.asList(
                new SourceSet(
                    SourceSet.Type.CODE,
                    Collections.singletonList(module.sourceRoot.toFile()),
                    Collections.singletonList(module.classesDir.toFile())),
                new SourceSet(
                    SourceSet.Type.TEST,
                    Collections.singletonList(
                        module.sourceRoot.getParent().getParent().resolve("test/java").toFile()),
                    Collections.singletonList(
                        module.classesDir.getParent().resolve("test-classes").toFile()))));
    return factory.moduleCoverage(module.moduleId, layout, executionSettings, session);
  }

  private Module module(String name) {
    return new Module(repoRoot.resolve(name));
  }

  private final class Module {
    private Path sourceRoot;
    private final Path classesDir;
    private final List<Path> extraSources = new ArrayList<>();
    private long moduleId;

    private Module(Path moduleDir) {
      this.sourceRoot = moduleDir.resolve("src/main/java");
      this.classesDir = moduleDir.resolve("target/classes");
    }

    private Module source(String relativePath, String content) throws IOException {
      write(sourceRoot.resolve(relativePath), content);
      return this;
    }

    private Module sourceRoot(Path sourceRoot) {
      this.sourceRoot = sourceRoot;
      return this;
    }

    private Module compile(String... options) throws IOException {
      List<String> args = new ArrayList<>();
      args.add("-d");
      args.add(classesDir.toString());
      args.addAll(options.length > 0 ? Arrays.asList(options) : Collections.singletonList("-g"));
      List<Path> sources = new ArrayList<>(extraSources);
      Files.walk(sourceRoot).filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
      for (Path source : sources) {
        args.add(source.toString());
      }
      Files.createDirectories(classesDir);
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      assertEquals(0, compiler.run(null, null, null, args.toArray(new String[0])), "javac failed");
      return this;
    }

    private void run(
        JacocoCoverageProcessor processor, String className, String method, int... args)
        throws Exception {
      run(moduleId, className, method, args);
    }

    /**
     * Runs one method of a class of this module under JaCoCo, the way a forked test JVM would, and
     * sends the execution data to the module.
     */
    private void run(long targetModuleId, String className, String method, int... args)
        throws Exception {
      String resource = className.replace('.', '/') + ".class";
      byte[] original = Files.readAllBytes(classesDir.resolve(resource));

      IRuntime runtime = new LoggerRuntime();
      RuntimeData data = new RuntimeData();
      runtime.startup(data);
      try {
        byte[] instrumented = new Instrumenter(runtime).instrument(original, className);
        Class<?> clazz = new SingleClassLoader(className, instrumented).loadClass(className);
        Class<?>[] parameterTypes = new Class<?>[args.length];
        Object[] arguments = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
          parameterTypes[i] = int.class;
          arguments[i] = args[i];
        }
        Method m = clazz.getMethod(method, parameterTypes);
        m.invoke(null, arguments);

        ExecutionDataStore executionData = new ExecutionDataStore();
        data.collect(executionData, new SessionInfoStore(), false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ExecutionDataWriter writer = new ExecutionDataWriter(out);
        executionData.accept(writer);
        writer.flush();

        moduleSignalRouter.onModuleSignalReceived(
            new ModuleCoverageDataJacoco(DDTraceId.from(1), targetModuleId, out.toByteArray()));
      } finally {
        runtime.shutdown();
      }
    }

    /**
     * Instantiates {@code className}, invokes its no-arg {@code compute()} method under JaCoCo, and
     * returns the per-test {@link LineCoverageStore} covered lines for {@code repoPath}.
     */
    private BitSet collectPerTestLineCoverage(
        String className, String repoPath, boolean excludeConstructors) throws Exception {
      String internalName = className.replace('.', '/');
      String resource = internalName + ".class";
      byte[] original = Files.readAllBytes(classesDir.resolve(resource));

      IRuntime runtime = new LoggerRuntime();
      RuntimeData data = new RuntimeData();
      runtime.startup(data);
      try {
        byte[] instrumented = new Instrumenter(runtime).instrument(original, className);
        Class<?> clazz =
            new SingleClassLoader(className, instrumented, original).loadClass(className);
        Object instance = clazz.getDeclaredConstructor().newInstance();
        clazz.getMethod("compute").invoke(instance);

        ExecutionDataStore executionDataStore = new ExecutionDataStore();
        data.collect(executionDataStore, new SessionInfoStore(), false);
        ExecutionData executionData = null;
        for (ExecutionData candidate : executionDataStore.getContents()) {
          if (internalName.equals(candidate.getName())) {
            executionData = candidate;
            break;
          }
        }
        assertNotNull(executionData);

        CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
        SourcePathResolver resolver = mock(SourcePathResolver.class);
        when(resolver.getSourcePaths(clazz)).thenReturn(Collections.singletonList(repoPath));
        LineCoverageStore.Factory storeFactory =
            new LineCoverageStore.Factory(metrics, resolver, excludeConstructors);
        boolean[] probes = executionData.getProbes();
        storeFactory.setTotalProbeCount(internalName, probes.length);
        CoverageStore store = storeFactory.create(null);
        for (int i = 0; i < probes.length; i++) {
          if (probes[i]) {
            store.getProbes().record(clazz, executionData.getId(), i);
          }
        }
        assertTrue(store.report(DDTraceId.ONE, 1L, 1L));
        TestReport report = store.getReport();
        assertNotNull(report);
        assertEquals(1, report.getTestReportFileEntries().size());
        return report.getTestReportFileEntries().iterator().next().getCoveredLines();
      } finally {
        runtime.shutdown();
      }
    }
  }

  private static final class SingleClassLoader extends ClassLoader {
    private final String className;
    private final byte[] bytes;
    private final byte[] resourceBytes;

    private SingleClassLoader(String className, byte[] bytes) {
      this(className, bytes, null);
    }

    private SingleClassLoader(String className, byte[] bytes, byte[] resourceBytes) {
      super(JacocoCoverageProcessorTest.class.getClassLoader());
      this.className = className;
      this.bytes = bytes;
      this.resourceBytes = resourceBytes;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (name.equals(className)) {
        synchronized (getClassLoadingLock(name)) {
          Class<?> c = findLoadedClass(name);
          if (c == null) {
            c = defineClass(name, bytes, 0, bytes.length);
          }
          return c;
        }
      }
      return super.loadClass(name, resolve);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if (resourceBytes != null && name.equals(className.replace('.', '/') + ".class")) {
        return new ByteArrayInputStream(resourceBytes);
      }
      return super.getResourceAsStream(name);
    }
  }

  private static void write(Path file, String content) throws IOException {
    Files.createDirectories(file.getParent());
    Files.write(file, content.getBytes(StandardCharsets.UTF_8));
  }

  private static String expectedReport(String fixtureName) throws IOException {
    return readResource(
        JacocoCoverageProcessorTest.class, "jacoco-coverage-processor/" + fixtureName);
  }
}
