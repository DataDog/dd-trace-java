package datadog.trace.civisibility;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestMetadata;
import datadog.trace.api.civisibility.coverage.CoveragePercentageBridge;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.NoOpCoverageStore;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.config.JvmInfo;
import datadog.trace.civisibility.coverage.SkippableAwareCoverageStoreFactory;
import datadog.trace.civisibility.coverage.file.FileCoverageStore;
import datadog.trace.civisibility.coverage.line.LineCoverageStore;
import datadog.trace.civisibility.coverage.probe.ProbeCoverageStore;
import datadog.trace.civisibility.coverage.report.CoverageProcessor;
import datadog.trace.civisibility.coverage.report.CoverageReportUploader;
import datadog.trace.civisibility.coverage.report.JacocoCoverageProcessor;
import datadog.trace.civisibility.coverage.report.child.ChildProcessCoverageReporter;
import datadog.trace.civisibility.coverage.report.child.JacocoChildProcessCoverageReporter;
import datadog.trace.civisibility.domain.buildsystem.ModuleSignalRouter;
import java.util.Map;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Services that are related to per-test code coverage and coverage report uploads. The scope is
 * session/module.
 */
public class CiVisibilityCoverageServices {

  private static final Logger LOGGER = LoggerFactory.getLogger(CiVisibilityCoverageServices.class);

  /**
   * Whether per-test coverage uses line probes. They need the repository root: without it they find
   * no source file for any class, so they would cover every class and drop every hit.
   */
  static boolean usesLineProbes(Config config, @Nullable String repoRoot) {
    if (!config.isCiVisibilityCoverageLineProbesEnabled()) {
      return false;
    }
    if (repoRoot == null) {
      LOGGER.debug("Per-test line coverage is off because the repository root is unknown");
      return false;
    }
    return true;
  }

  /** Services used in the parent process (build system). */
  static class Parent {
    final ModuleSignalRouter moduleSignalRouter;
    final CoverageProcessor.Factory<?> coverageProcessorFactory;

    Parent(CiVisibilityServices services, CiVisibilityRepoServices repoServices) {
      moduleSignalRouter = new ModuleSignalRouter();

      ExecutionSettings executionSettings =
          repoServices.executionSettingsFactory.create(JvmInfo.CURRENT_JVM, null);
      CoverageReportUploader coverageReportUploader =
          executionSettings.isCodeCoverageReportUploadEnabled()
              ? new CoverageReportUploader(
                  services.ciIntake,
                  repoServices.ciTags,
                  services.config.getCodeCoverageFlags(),
                  services.metricCollector)
              : null;

      coverageProcessorFactory =
          new JacocoCoverageProcessor.Factory(
              services.config,
              repoServices.repoIndexProvider,
              coverageReportUploader,
              repoServices.repoRoot,
              moduleSignalRouter);
    }
  }

  /** Services used in the children processes (JVMs forked to run tests). */
  static class Child {
    final CoverageStore.Factory coverageStoreFactory;
    final ChildProcessCoverageReporter coverageReporter;

    Child(
        CiVisibilityServices services,
        CiVisibilityRepoServices repoServices,
        ExecutionSettings executionSettings) {
      coverageReporter =
          new JacocoChildProcessCoverageReporter(CoveragePercentageBridge::getJacocoCoverageData);

      coverageStoreFactory = buildCoverageStoreFactory(services, repoServices, executionSettings);
    }

    private static CoverageStore.Factory buildCoverageStoreFactory(
        CiVisibilityServices services,
        CiVisibilityRepoServices repoServices,
        ExecutionSettings executionSettings) {

      CoverageStore.Factory factory;
      if (!services.config.isCiVisibilityCodeCoverageEnabled()) {
        factory = new NoOpCoverageStore.Factory();
      } else if (usesLineProbes(services.config, repoServices.repoRoot)
          && ProbeRecorder.isAvailable()) {
        // every test that runs is covered, so the factory is not skippable-aware; every test also
        // needs its own window, since a window resets the probes its test hit
        return new ProbeCoverageStore.Factory(
            services.metricCollector, repoServices.sourcePathResolver);
      } else if (services.config.isCiVisibilityCoverageLinesEnabled()) {
        factory =
            new LineCoverageStore.Factory(
                services.metricCollector, repoServices.sourcePathResolver);
      } else {
        factory =
            new FileCoverageStore.Factory(
                services.metricCollector, repoServices.sourcePathResolver);
      }

      if (executionSettings.isItrEnabled()) {
        Map<TestIdentifier, TestMetadata> skippableTests = executionSettings.getSkippableTests();
        return new SkippableAwareCoverageStoreFactory(skippableTests.keySet(), factory);
      } else {
        return factory;
      }
    }
  }
}
