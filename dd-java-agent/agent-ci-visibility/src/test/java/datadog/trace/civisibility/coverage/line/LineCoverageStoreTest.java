package datadog.trace.civisibility.coverage.line;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.communication.util.IOUtils;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.TestReport;
import datadog.trace.api.civisibility.coverage.TestReportFileEntry;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityDistributionMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.CoverageErrorType;
import datadog.trace.civisibility.coverage.line.LineCoverageStore.AnalysisCacheKey;
import datadog.trace.civisibility.source.BestEffortSourcePathResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.data.ExecutionData;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.IRuntime;
import org.jacoco.core.runtime.LoggerRuntime;
import org.jacoco.core.runtime.RuntimeData;
import org.junit.jupiter.api.Test;

class LineCoverageStoreTest {

  @Test
  void unresolvedResourceDoesNotAbortCoverageReport() {
    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver delegate = mock(SourcePathResolver.class);
    when(delegate.getResourcePaths("known.feature")).thenReturn(singletonList("known.feature"));
    when(delegate.getResourcePaths("/repo/missing.feature")).thenReturn(emptyList());
    CoverageStore store =
        new LineCoverageStore.Factory(metrics, new BestEffortSourcePathResolver(delegate))
            .create(null);
    store.getProbes().recordNonCodeResource("known.feature");
    store.getProbes().recordNonCodeResource("/repo/missing.feature");

    assertTrue(store.report(DDTraceId.ONE, 1L, 1L));
    assertEquals(1, store.getReport().getTestReportFileEntries().size());
    assertEquals(
        "known.feature",
        store.getReport().getTestReportFileEntries().iterator().next().getSourceFileName());
    verify(metrics).add(CiVisibilityCountMetric.CODE_COVERAGE_ERRORS, 1, CoverageErrorType.PATH);
  }

  @Test
  void defaultModeRecordsZeroFileSampleWhenAllPathsFailToResolve() {
    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver delegate = mock(SourcePathResolver.class);
    when(delegate.getResourcePaths("/repo/missing.feature")).thenReturn(emptyList());
    CoverageStore store =
        new LineCoverageStore.Factory(metrics, new BestEffortSourcePathResolver(delegate), false)
            .create(null);
    store.getProbes().recordNonCodeResource("/repo/missing.feature");

    assertFalse(store.report(DDTraceId.ONE, 1L, 1L));
    assertNotNull(store.getReport());
    assertTrue(store.getReport().getTestReportFileEntries().isEmpty());
    verify(metrics).add(CiVisibilityCountMetric.CODE_COVERAGE_ERRORS, 1, CoverageErrorType.PATH);
    verify(metrics).add(CiVisibilityDistributionMetric.CODE_COVERAGE_FILES, 0);
  }

  @Test
  void cacheKeyReusesAnalysisForSameClassAndProbes() {
    AnalysisCacheKey key = new AnalysisCacheKey(1L, new boolean[] {true, false, true, false});
    AnalysisCacheKey same = new AnalysisCacheKey(1L, new boolean[] {true, false, true, false});
    // identical class id + probe set must collide so the analysis is reused
    assertEquals(key, same);
    assertEquals(key.hashCode(), same.hashCode());
  }

  @Test
  void cacheKeyDistinguishesClassesAndProbeSets() {
    AnalysisCacheKey key = new AnalysisCacheKey(1L, new boolean[] {true, false, true});
    // a different class or a different probe set must NOT hit the same cache entry
    assertNotEquals(key, new AnalysisCacheKey(2L, new boolean[] {true, false, true}));
    assertNotEquals(key, new AnalysisCacheKey(1L, new boolean[] {true, true, true}));
  }

  @Test
  void cacheKeyIgnoresTrailingUnsetProbes() {
    // The key bit-packs the activated probe set; trailing probes that never fire don't change
    // coverage, so padding differences must not create distinct entries.
    AnalysisCacheKey shortKey = new AnalysisCacheKey(1L, new boolean[] {true, false, true});
    AnalysisCacheKey padded =
        new AnalysisCacheKey(1L, new boolean[] {true, false, true, false, false});
    assertEquals(shortKey, padded);
    assertEquals(shortKey.hashCode(), padded.hashCode());
  }

  @Test
  void defaultModeReportsCoverageWhenOnlyConstructorRuns() throws Exception {
    JacocoExecution exec = runWithJacoco(JavaLineSample.class, false);

    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver sourcePathResolver = mock(SourcePathResolver.class);
    when(sourcePathResolver.getSourcePaths(JavaLineSample.class))
        .thenReturn(singletonList("src/test/java/JavaLineSample.java"));

    LineCoverageStore.Factory factory =
        new LineCoverageStore.Factory(metrics, sourcePathResolver, false);
    CoverageStore store = recordExecution(factory, JavaLineSample.class, exec);

    assertTrue(store.report(DDTraceId.ONE, 1L, 1L));
    TestReport report = store.getReport();
    assertNotNull(report);
    assertEquals(1, report.getTestReportFileEntries().size());
    TestReportFileEntry entry = report.getTestReportFileEntries().iterator().next();
    assertEquals("src/test/java/JavaLineSample.java", entry.getSourceFileName());
    assertFalse(entry.getCoveredLines().isEmpty());
  }

  @Test
  void excludeConstructorsSkipsConstructorOnlyCoverageAndPreservesLinesWhenMethodRuns()
      throws Exception {
    JacocoExecution ctorOnly = runWithJacoco(JavaLineSample.class, false);
    JacocoExecution ctorAndMethod = runWithJacoco(JavaLineSample.class, true);

    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver sourcePathResolver = mock(SourcePathResolver.class);
    when(sourcePathResolver.getSourcePaths(JavaLineSample.class))
        .thenReturn(singletonList("src/test/java/JavaLineSample.java"));

    LineCoverageStore.Factory factory =
        new LineCoverageStore.Factory(metrics, sourcePathResolver, true);

    // 1. Constructor + static initializer only: excluded completely (first call populates cache,
    // second call hits cached NO_COVERED_METHODS sentinel).
    CoverageStore ctorOnlyStore = recordExecution(factory, JavaLineSample.class, ctorOnly);
    assertFalse(ctorOnlyStore.report(DDTraceId.ONE, 1L, 1L));
    assertNull(ctorOnlyStore.getReport());

    CoverageStore ctorOnlyCachedStore = recordExecution(factory, JavaLineSample.class, ctorOnly);
    assertFalse(ctorOnlyCachedStore.report(DDTraceId.ONE, 1L, 2L));
    assertNull(ctorOnlyCachedStore.getReport());

    // 2. Constructor + regular method: file is reported with all executed lines (including
    // constructor/initializer lines) so ITR coverage backfill retains constructor lines for
    // exercised classes when this test is skipped.
    LineCoverageStore.Factory defaultFactory =
        new LineCoverageStore.Factory(metrics, sourcePathResolver, false);
    CoverageStore defaultStore =
        recordExecution(defaultFactory, JavaLineSample.class, ctorAndMethod);
    assertTrue(defaultStore.report(DDTraceId.ONE, 1L, 3L));
    BitSet defaultLines =
        defaultStore.getReport().getTestReportFileEntries().iterator().next().getCoveredLines();

    CoverageStore filteredStore = recordExecution(factory, JavaLineSample.class, ctorAndMethod);
    assertTrue(filteredStore.report(DDTraceId.ONE, 1L, 4L));
    TestReport filteredReport = filteredStore.getReport();
    assertNotNull(filteredReport);
    assertEquals(1, filteredReport.getTestReportFileEntries().size());
    BitSet filteredLines =
        filteredReport.getTestReportFileEntries().iterator().next().getCoveredLines();
    assertEquals(
        defaultLines,
        filteredLines,
        "Exercised class should retain all covered lines (including constructor lines) for ITR backfill");
  }

  @Test
  void excludeConstructorsPreservesCoverageForJacocoFilteredEnumValues() throws Exception {
    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver sourcePathResolver = mock(SourcePathResolver.class);
    when(sourcePathResolver.getSourcePaths(SampleEnum.class))
        .thenReturn(singletonList("src/test/java/SampleEnum.java"));

    LineCoverageStore.Factory factory =
        new LineCoverageStore.Factory(metrics, sourcePathResolver, true);

    // 1. Calling SampleEnum.values() on first load activates <clinit>/<init> AND values().
    // JaCoCo's EnumFilter strips values() from IClassCoverage, but unfiltered probe ownership must
    // still preserve the file entry.
    JacocoExecution firstLoadValues =
        runWithJacocoAction(
            SampleEnum.class,
            false,
            loaded -> {
              try {
                loaded.getDeclaredMethod("values").invoke(null);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    CoverageStore firstLoadStore = recordExecution(factory, SampleEnum.class, firstLoadValues);
    assertTrue(firstLoadStore.report(DDTraceId.ONE, 1L, 10L));
    TestReport firstLoadReport = firstLoadStore.getReport();
    assertNotNull(firstLoadReport);
    assertEquals(1, firstLoadReport.getTestReportFileEntries().size());
    TestReportFileEntry firstLoadEntry =
        firstLoadReport.getTestReportFileEntries().iterator().next();
    assertEquals("src/test/java/SampleEnum.java", firstLoadEntry.getSourceFileName());
    assertFalse(firstLoadEntry.getCoveredLines().isEmpty());

    // 2. Calling SampleEnum.values() after the enum is already initialized activates only values().
    JacocoExecution valuesOnly =
        runWithJacocoAction(
            SampleEnum.class,
            true,
            loaded -> {
              try {
                loaded.getDeclaredMethod("values").invoke(null);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    CoverageStore valuesOnlyStore = recordExecution(factory, SampleEnum.class, valuesOnly);
    assertTrue(valuesOnlyStore.report(DDTraceId.ONE, 1L, 11L));
    TestReport valuesOnlyReport = valuesOnlyStore.getReport();
    assertNotNull(valuesOnlyReport);
    assertEquals(1, valuesOnlyReport.getTestReportFileEntries().size());
    TestReportFileEntry valuesOnlyEntry =
        valuesOnlyReport.getTestReportFileEntries().iterator().next();
    assertEquals("src/test/java/SampleEnum.java", valuesOnlyEntry.getSourceFileName());
    assertTrue(valuesOnlyEntry.getCoveredLines().isEmpty());

    // 3. Instantiating a class whose only executed method is a private empty no-arg constructor
    // (filtered out by JaCoCo's PrivateEmptyNoArgConstructorFilter) must still be excluded.
    JacocoExecution privateEmptyCtor =
        runWithJacocoAction(
            PrivateEmptyCtorSample.class,
            false,
            loaded -> {
              try {
                java.lang.reflect.Constructor<?> ctor = loaded.getDeclaredConstructor();
                ctor.setAccessible(true);
                ctor.newInstance();
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    when(sourcePathResolver.getSourcePaths(PrivateEmptyCtorSample.class))
        .thenReturn(singletonList("src/test/java/PrivateEmptyCtorSample.java"));
    CoverageStore privateCtorStore =
        recordExecution(factory, PrivateEmptyCtorSample.class, privateEmptyCtor);
    assertFalse(privateCtorStore.report(DDTraceId.ONE, 1L, 12L));
    assertNull(privateCtorStore.getReport());
  }

  @Test
  void excludeConstructorsPreservesCoverageWhenClassBytesAreUnmatched() throws Exception {
    // 1. Direct SourceAnalyzer check for isNoMatch().
    IClassCoverage unmatchedCoverage = mock(IClassCoverage.class);
    when(unmatchedCoverage.isNoMatch()).thenReturn(true);
    BitSet lines = new BitSet();
    SourceAnalyzer analyzer = new SourceAnalyzer(lines, true);
    analyzer.visitCoverage(unmatchedCoverage);
    assertTrue(analyzer.hasCoveredMethods());
    assertTrue(lines.isEmpty());

    // 2. End-to-end LineCoverageStore check when recorded classId does not match class resource.
    JacocoExecution exec = runWithJacoco(JavaLineSample.class, true);
    JacocoExecution unmatchedExec =
        new JacocoExecution(exec.internalClassName, exec.classId ^ 1L, exec.probes);

    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    SourcePathResolver sourcePathResolver = mock(SourcePathResolver.class);
    when(sourcePathResolver.getSourcePaths(JavaLineSample.class))
        .thenReturn(singletonList("src/test/java/JavaLineSample.java"));

    LineCoverageStore.Factory factory =
        new LineCoverageStore.Factory(metrics, sourcePathResolver, true);
    CoverageStore store = recordExecution(factory, JavaLineSample.class, unmatchedExec);

    assertTrue(store.report(DDTraceId.ONE, 1L, 20L));
    TestReport report = store.getReport();
    assertNotNull(report);
    assertEquals(1, report.getTestReportFileEntries().size());
    TestReportFileEntry entry = report.getTestReportFileEntries().iterator().next();
    assertEquals("src/test/java/JavaLineSample.java", entry.getSourceFileName());
    assertTrue(entry.getCoveredLines().isEmpty());
  }

  private static CoverageStore recordExecution(
      LineCoverageStore.Factory factory, Class<?> clazz, JacocoExecution exec) {
    factory.setTotalProbeCount(exec.internalClassName, exec.probes.length);
    CoverageStore store = factory.create(null);
    for (int i = 0; i < exec.probes.length; i++) {
      if (exec.probes[i]) {
        store.getProbes().record(clazz, exec.classId, i);
      }
    }
    return store;
  }

  private static JacocoExecution runWithJacoco(Class<?> targetClass, boolean invokeMethod)
      throws Exception {
    return runWithJacocoAction(
        targetClass,
        false,
        loaded -> {
          try {
            Object instance = loaded.getDeclaredConstructor().newInstance();
            if (invokeMethod) {
              loaded.getDeclaredMethod("compute").invoke(instance);
            }
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
  }

  private static JacocoExecution runWithJacocoAction(
      Class<?> targetClass, boolean resetAfterClassInit, Consumer<Class<?>> action)
      throws Exception {
    IRuntime runtime = new LoggerRuntime();
    Instrumenter instrumenter = new Instrumenter(runtime);
    String internalName = targetClass.getName().replace('.', '/');
    byte[] instrumented;
    try (InputStream is =
        targetClass.getClassLoader().getResourceAsStream(internalName + ".class")) {
      assertNotNull(is);
      ByteArrayOutputStream classBytesOut = new ByteArrayOutputStream();
      IOUtils.readFully(is, classBytesOut);
      instrumented = instrumenter.instrument(classBytesOut.toByteArray(), targetClass.getName());
    }

    RuntimeData data = new RuntimeData();
    runtime.startup(data);
    try {
      Map<String, byte[]> definitions = new HashMap<>();
      definitions.put(targetClass.getName(), instrumented);
      ClassLoader loader =
          new ClassLoader(targetClass.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
              byte[] bytes = definitions.get(name);
              if (bytes != null) {
                synchronized (getClassLoadingLock(name)) {
                  Class<?> c = findLoadedClass(name);
                  if (c == null) {
                    c = defineClass(name, bytes, 0, bytes.length);
                  }
                  if (resolve) {
                    resolveClass(c);
                  }
                  return c;
                }
              }
              return super.loadClass(name, resolve);
            }
          };

      Class<?> loaded = loader.loadClass(targetClass.getName());
      if (resetAfterClassInit) {
        Class.forName(targetClass.getName(), true, loader);
        data.reset();
      }
      action.accept(loaded);

      ExecutionDataStore executionDataStore = new ExecutionDataStore();
      data.collect(executionDataStore, new org.jacoco.core.data.SessionInfoStore(), false);
      ExecutionData executionData = null;
      for (ExecutionData candidate : executionDataStore.getContents()) {
        if (internalName.equals(candidate.getName())) {
          executionData = candidate;
          break;
        }
      }
      assertNotNull(executionData);
      return new JacocoExecution(internalName, executionData.getId(), executionData.getProbes());
    } finally {
      runtime.shutdown();
    }
  }

  private static final class JacocoExecution {
    final String internalClassName;
    final long classId;
    final boolean[] probes;

    JacocoExecution(String internalClassName, long classId, boolean[] probes) {
      this.internalClassName = internalClassName;
      this.classId = classId;
      this.probes = probes;
    }
  }

  public static class JavaLineSample {
    private static final int BASE;

    static {
      BASE = 10;
    }

    private final int offset;

    public JavaLineSample() {
      this.offset = 32;
    }

    public int compute() {
      return BASE + offset;
    }
  }

  public enum SampleEnum {
    ALPHA,
    BETA
  }

  public static final class PrivateEmptyCtorSample {
    private PrivateEmptyCtorSample() {}

    public static int helper() {
      return 1;
    }
  }
}
