package datadog.trace.instrumentation.testng;

import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.instrumentation.testng.execution.RetryAnalyzer;
import datadog.trace.util.Strings;
import java.util.List;
import javax.annotation.Nullable;
import org.testng.IConfigurationListener;
import org.testng.IRetryAnalyzer;
import org.testng.ITestClass;
import org.testng.ITestContext;
import org.testng.ITestListener;
import org.testng.ITestResult;

public class TracingListener extends TestNGClassListener
    implements ITestListener, IConfigurationListener {

  public static final String FRAMEWORK_NAME = "testng";
  public static final String FRAMEWORK_VERSION = TestNGUtils.getTestNGVersion();

  private static final String DEFAULT_SKIP_REASON = "Skipped by TestNG";

  private static final boolean TEST_START_MISSING_ON_SKIP =
      TestNGUtils.isTestStartMissingOnSkip(FRAMEWORK_VERSION);

  @Override
  public void onStart(final ITestContext context) {
    // ignore
  }

  @Override
  public void onFinish(final ITestContext context) {
    TestEventsHandlerHolder.clearPolicyClaims(context);
  }

  @Override
  protected void onBeforeClass(ITestClass testClass, boolean parallelized) {
    TestSuiteDescriptor suiteDescriptor = TestNGUtils.toSuiteDescriptor(testClass);
    String testSuiteName = testClass.getName();
    Class<?> testSuiteClass = testClass.getRealClass();
    List<String> groups = TestNGUtils.getGroups(testClass);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestSuiteStart(
        suiteDescriptor,
        testSuiteName,
        FRAMEWORK_NAME,
        FRAMEWORK_VERSION,
        testSuiteClass,
        groups,
        parallelized,
        TestFrameworkInstrumentation.TESTNG,
        null);
  }

  @Override
  protected void onAfterClass(ITestClass testClass) {
    TestSuiteDescriptor suiteDescriptor = TestNGUtils.toSuiteDescriptor(testClass);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestSuiteFinish(suiteDescriptor, null);
  }

  @Override
  public void onConfigurationSuccess(ITestResult result) {
    // ignore
  }

  @Override
  public void onConfigurationFailure(ITestResult result) {
    // suite setup or suite teardown failed
    TestSuiteDescriptor suiteDescriptor =
        TestNGUtils.toSuiteDescriptor(result.getMethod().getTestClass());
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestSuiteFailure(
        suiteDescriptor, result.getThrowable());
  }

  @Override
  public void onConfigurationSkip(ITestResult result) {
    // ignore
  }

  @Override
  public void onTestStart(final ITestResult result) {
    TestSuiteDescriptor suiteDescriptor =
        TestNGUtils.toSuiteDescriptor(result.getMethod().getTestClass());
    String testName = TestNGUtils.getTestName(result);
    String testParameters = TestNGUtils.getParameters(result);
    List<String> groups = TestNGUtils.getGroups(result);
    TestSourceData testSourceData = TestNGUtils.toTestSourceData(result);

    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestStart(
        suiteDescriptor,
        result,
        testName,
        FRAMEWORK_NAME,
        FRAMEWORK_VERSION,
        testParameters,
        groups,
        testSourceData,
        null,
        executionTracker(result));
  }

  @Nullable
  private TestExecutionTracker executionTracker(final ITestResult result) {
    IRetryAnalyzer retryAnalyzer = TestNGUtils.getRetryAnalyzer(result);
    if (retryAnalyzer instanceof RetryAnalyzer) {
      RetryAnalyzer datadogAnalyzer = (RetryAnalyzer) retryAnalyzer;
      return datadogAnalyzer.getExecutionTracker();
    }
    return null;
  }

  @Override
  public void onTestSuccess(final ITestResult result) {
    TestExecutionTracker executionTracker = executionTracker(result);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestFinish(result, null, executionTracker);
  }

  @Override
  public void onTestFailure(final ITestResult result) {
    Throwable throwable = result.getThrowable();
    TestExecutionTracker executionTracker = executionTracker(result);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestFailure(result, throwable);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestFinish(result, null, executionTracker);
  }

  @Override
  public void onTestFailedButWithinSuccessPercentage(final ITestResult result) {
    onTestFailure(result);
  }

  @Override
  public void onTestSkipped(final ITestResult result) {
    if (TEST_START_MISSING_ON_SKIP && !TestEventsHandlerHolder.isTestInProgress(result)) {
      // TestNG 6 can notify a skip without notifying the start first. On TestNG 7, a test that
      // is not in progress was already reported by the retry instrumentation, so it is ignored
      onTestStart(result);
    }
    Throwable throwable = result.getThrowable();
    if (TestNGUtils.wasRetried(result)) {
      // TestNG reports tests retried with IRetryAnalyzer as skipped,
      // this is done to avoid failing the build when retrying tests.
      // We want to report such tests as failed to Datadog,
      // to provide more accurate data (and to enable flakiness detection)
      TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestFailure(result, throwable);
    } else {
      // Typically the way of skipping a TestNG test is throwing a SkipException
      String reason = throwable != null ? throwable.getMessage() : null;
      TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestSkip(
          result, Strings.isNotBlank(reason) ? reason : DEFAULT_SKIP_REASON);
    }
    TestExecutionTracker executionTracker = executionTracker(result);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER.onTestFinish(result, null, executionTracker);
  }
}
