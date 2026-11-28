package datadog.trace.civisibility.domain.buildsystem;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.civisibility.domain.SpanTagsPropagator.TagMergeSpec;

import datadog.trace.api.Config;
import datadog.trace.api.DDTags;
import datadog.trace.api.civisibility.domain.BuildModuleLayout;
import datadog.trace.api.civisibility.domain.BuildSessionSettings;
import datadog.trace.api.civisibility.domain.JavaAgent;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.HasCustomBuckets;
import datadog.trace.api.civisibility.telemetry.tag.Provider;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.codeowners.Codeowners;
import datadog.trace.civisibility.config.DynamicAutoTestRetrySettings;
import datadog.trace.civisibility.config.ExecutionSettings;
import datadog.trace.civisibility.config.ExecutionSettingsFactory;
import datadog.trace.civisibility.config.JvmInfo;
import datadog.trace.civisibility.coverage.probe.ProbeClassCache;
import datadog.trace.civisibility.coverage.report.CoverageProcessor;
import datadog.trace.civisibility.decorator.TestDecorator;
import datadog.trace.civisibility.domain.AbstractTestSession;
import datadog.trace.civisibility.domain.BuildSystemSession;
import datadog.trace.civisibility.domain.InstrumentationType;
import datadog.trace.civisibility.ipc.ErrorResponse;
import datadog.trace.civisibility.ipc.ExecutionSettingsRequest;
import datadog.trace.civisibility.ipc.ExecutionSettingsResponse;
import datadog.trace.civisibility.ipc.RepoIndexRequest;
import datadog.trace.civisibility.ipc.RepoIndexResponse;
import datadog.trace.civisibility.ipc.SignalResponse;
import datadog.trace.civisibility.ipc.SignalServer;
import datadog.trace.civisibility.ipc.SignalType;
import datadog.trace.civisibility.source.LinesResolver;
import datadog.trace.civisibility.source.SourcePathResolver;
import datadog.trace.civisibility.source.index.RepoIndex;
import datadog.trace.civisibility.source.index.RepoIndexProvider;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

public class BuildSystemSessionImpl<T extends CoverageProcessor> extends AbstractTestSession
    implements BuildSystemSession {

  private final String startCommand;
  private final ModuleSignalRouter moduleSignalRouter;
  private final ExecutionSettingsFactory executionSettingsFactory;
  private final SignalServer signalServer;
  private final RepoIndexProvider repoIndexProvider;
  private final CoverageProcessor.Factory<T> coverageProcessorFactory;
  private final T coverageProcessor;
  private final BuildSessionSettings settings;

  private final Object classCacheLock = new Object();
  private boolean classCacheDirectoryCreated;
  @Nullable private File classCacheDirectory;

  public BuildSystemSessionImpl(
      String projectName,
      String startCommand,
      @Nullable Long startTime,
      Provider ciProvider,
      Config config,
      CiVisibilityMetricCollector metricCollector,
      ModuleSignalRouter moduleSignalRouter,
      TestDecorator testDecorator,
      SourcePathResolver sourcePathResolver,
      Codeowners codeowners,
      LinesResolver linesResolver,
      ExecutionSettingsFactory executionSettingsFactory,
      SignalServer signalServer,
      RepoIndexProvider repoIndexProvider,
      CoverageProcessor.Factory<T> coverageProcessorFactory) {
    super(
        projectName,
        startTime,
        InstrumentationType.BUILD,
        ciProvider,
        config,
        metricCollector,
        testDecorator,
        sourcePathResolver,
        codeowners,
        linesResolver);
    this.startCommand = startCommand;
    this.moduleSignalRouter = moduleSignalRouter;
    this.executionSettingsFactory = executionSettingsFactory;
    this.signalServer = signalServer;
    this.repoIndexProvider = repoIndexProvider;
    this.coverageProcessorFactory = coverageProcessorFactory;
    this.coverageProcessor = coverageProcessorFactory.sessionCoverage(span.getSpanId());

    ExecutionSettings executionSettings =
        executionSettingsFactory.create(JvmInfo.CURRENT_JVM, null);
    this.settings =
        new BuildSessionSettings(
            executionSettings.isCodeCoverageReportUploadEnabled(),
            getCoverageIncludedPackages(config, repoIndexProvider),
            config.getCiVisibilityCodeCoverageExcludes());

    DynamicAutoTestRetrySettings dynamicAtrSettings =
        executionSettings.getDynamicAutoTestRetrySettings();
    if (dynamicAtrSettings.isEnabled()) {
      metricCollector.add(
          CiVisibilityCountMetric.DYNAMIC_ATR_RETRIES_ENABLED,
          1,
          dynamicAtrSettings.isCustom() ? HasCustomBuckets.TRUE : null);
    }

    signalServer.registerSignalHandler(
        SignalType.MODULE_EXECUTION_RESULT, moduleSignalRouter::onModuleSignalReceived);
    signalServer.registerSignalHandler(
        SignalType.MODULE_COVERAGE_DATA_JACOCO, moduleSignalRouter::onModuleSignalReceived);
    signalServer.registerSignalHandler(
        SignalType.REPO_INDEX_REQUEST, this::onRepoIndexRequestReceived);
    signalServer.registerSignalHandler(
        SignalType.EXECUTION_SETTINGS_REQUEST, this::onExecutionSettingsRequestReceived);
    signalServer.start();

    setTag(Tags.TEST_COMMAND, startCommand);
  }

  private static List<String> getCoverageIncludedPackages(
      Config config, RepoIndexProvider repoIndexProvider) {
    if (!config.isCiVisibilityCodeCoverageEnabled()) {
      return Collections.emptyList();
    }

    List<String> includedPackages = config.getCiVisibilityCodeCoverageIncludes();
    if (includedPackages != null && !includedPackages.isEmpty()) {
      return new ArrayList<>(includedPackages);
    } else {
      RepoIndex repoIndex = repoIndexProvider.getIndex();
      return new ArrayList<>(repoIndex.getRootPackages());
    }
  }

  private SignalResponse onRepoIndexRequestReceived(RepoIndexRequest request) {
    try {
      RepoIndex index = repoIndexProvider.getIndex();
      return new RepoIndexResponse(index);
    } catch (Exception e) {
      return new ErrorResponse("Error while building repo index: " + e.getMessage());
    }
  }

  private SignalResponse onExecutionSettingsRequestReceived(ExecutionSettingsRequest request) {
    try {
      JvmInfo jvmInfo = request.getJvmInfo();
      String moduleName = request.getModuleName();
      ExecutionSettings settings = executionSettingsFactory.create(jvmInfo, moduleName);
      return new ExecutionSettingsResponse(settings);

    } catch (Exception e) {
      return new ErrorResponse("Error while getting module execution settings: " + e.getMessage());
    }
  }

  @Override
  public BuildSystemModuleImpl testModuleStart(
      String moduleName,
      @Nullable Long startTime,
      BuildModuleLayout moduleLayout,
      JvmInfo jvmInfo,
      @Nullable Collection<Path> classpath,
      @Nullable JavaAgent jacocoAgent) {
    ExecutionSettings executionSettings = executionSettingsFactory.create(jvmInfo, moduleName);
    return new BuildSystemModuleImpl(
        span.spanContext(),
        moduleName,
        startCommand,
        startTime,
        signalServer.getAddress(),
        moduleLayout,
        classpath,
        jacocoAgent,
        config,
        metricCollector,
        testDecorator,
        sourcePathResolver,
        codeowners,
        linesResolver,
        moduleSignalRouter,
        coverageProcessorFactory,
        coverageProcessor,
        executionSettings,
        settings,
        classCacheDirectory(executionSettings),
        this::onModuleFinish);
  }

  /**
   * The directory that the test JVMs of the build share as their line probe class cache, created
   * with the first module that collects per-test coverage, or {@code null} if there is none to
   * create.
   */
  @Nullable
  private String classCacheDirectory(ExecutionSettings executionSettings) {
    String explicitDirectory = config.getCiVisibilityCoverageLineProbesClassCacheDir();
    if (!config.isCiVisibilityCoverageLineProbesEnabled()
        || !config.isCiVisibilityCoverageLineProbesClassCacheEnabled()
        || !executionSettings.isCodeCoverageEnabled()
        || (explicitDirectory != null && !explicitDirectory.isEmpty())) {
      return null;
    }
    synchronized (classCacheLock) {
      if (!classCacheDirectoryCreated) {
        classCacheDirectoryCreated = true;
        classCacheDirectory = ProbeClassCache.createBuildDirectory();
      }
      return classCacheDirectory != null ? classCacheDirectory.getPath() : null;
    }
  }

  @Override
  public AgentSpan testTaskStart(String taskName) {
    return startSpan("ci_visibility", taskName, span.spanContext());
  }

  private void onModuleFinish(AgentSpan moduleSpan) {
    // multiple modules can finish in parallel
    tagPropagator.propagateCiVisibilityTags(moduleSpan);
    tagPropagator.propagateTags(
        moduleSpan,
        TagMergeSpec.of(Tags.TEST_EARLY_FLAKE_ENABLED, Boolean::logicalOr),
        TagMergeSpec.of(Tags.TEST_EARLY_FLAKE_ABORT_REASON),
        TagMergeSpec.of(Tags.TEST_CODE_COVERAGE_ENABLED, Boolean::logicalOr),
        TagMergeSpec.of(Tags.TEST_ITR_TESTS_SKIPPING_ENABLED, Boolean::logicalOr),
        TagMergeSpec.of(Tags.TEST_ITR_TESTS_SKIPPING_TYPE),
        TagMergeSpec.of(Tags.TEST_ITR_TESTS_SKIPPING_COUNT, Long::sum),
        TagMergeSpec.of(Tags.TEST_CODE_COVERAGE_ERRORS, Long::sum),
        TagMergeSpec.of(DDTags.CI_ITR_TESTS_SKIPPED, Boolean::logicalOr),
        TagMergeSpec.of(Tags.TEST_TEST_MANAGEMENT_ENABLED, Boolean::logicalOr),
        TagMergeSpec.of(Tags.TEST_IS_ANDROID, Boolean::logicalOr),
        TagMergeSpec.of(DDTags.TEST_HAS_FAILED_TEST_REPLAY, Boolean::logicalOr),
        TagMergeSpec.of(DDTags.CI_LIBRARY_CONFIGURATION_ERROR_SETTINGS, Boolean::logicalOr),
        TagMergeSpec.of(DDTags.CI_LIBRARY_CONFIGURATION_ERROR_SKIPPABLE_TESTS, Boolean::logicalOr),
        TagMergeSpec.of(DDTags.CI_LIBRARY_CONFIGURATION_ERROR_FLAKY_TESTS, Boolean::logicalOr),
        TagMergeSpec.of(DDTags.CI_LIBRARY_CONFIGURATION_ERROR_KNOWN_TESTS, Boolean::logicalOr),
        TagMergeSpec.of(
            DDTags.CI_LIBRARY_CONFIGURATION_ERROR_TEST_MANAGEMENT_TESTS, Boolean::logicalOr));
  }

  @Override
  public BuildSessionSettings getSettings() {
    return settings;
  }

  @Override
  public void end(@Nullable Long endTime) {
    signalServer.stop();

    File cacheDirectory;
    synchronized (classCacheLock) {
      cacheDirectory = classCacheDirectory;
      classCacheDirectory = null;
    }
    if (cacheDirectory != null) {
      ProbeClassCache.deleteBuildDirectory(cacheDirectory);
    }

    Long coveragePercentage = coverageProcessor.processCoverageData();
    if (coveragePercentage != null) {
      setTag(Tags.TEST_CODE_COVERAGE_LINES_PERCENTAGE, coveragePercentage);

      Object testSkippingEnabled = span.getTag(Tags.TEST_ITR_TESTS_SKIPPING_ENABLED);
      if (testSkippingEnabled != null && (Boolean) testSkippingEnabled) {
        setTag(Tags.TEST_CODE_COVERAGE_BACKFILLED, true);
      }
    }

    super.end(endTime);
  }
}
