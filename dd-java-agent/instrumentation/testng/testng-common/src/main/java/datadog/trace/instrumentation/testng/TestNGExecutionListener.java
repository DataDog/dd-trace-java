package datadog.trace.instrumentation.testng;

import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import org.testng.IExecutionListener;
import org.testng.ITestResult;

public class TestNGExecutionListener implements IExecutionListener {

  private final TestEventsHandler<TestSuiteDescriptor, ITestResult> handler;

  public TestNGExecutionListener(TestEventsHandler<TestSuiteDescriptor, ITestResult> handler) {
    this.handler = handler;
  }

  @Override
  public void onExecutionStart() {
    // ignore
  }

  @Override
  public void onExecutionFinish() {
    TestEventsHandlerHolder.clearPolicyClaims(handler);
  }
}
