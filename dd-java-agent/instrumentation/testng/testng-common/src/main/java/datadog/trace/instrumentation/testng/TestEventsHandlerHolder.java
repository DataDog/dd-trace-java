package datadog.trace.instrumentation.testng;

import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.bootstrap.ContextStore;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.testng.ITestResult;

public abstract class TestEventsHandlerHolder {

  public static final class PolicyClaimKey {
    @Nullable private final Object instance;
    private final TestIdentifier testIdentifier;

    public PolicyClaimKey(@Nullable Object instance, TestIdentifier testIdentifier) {
      this.instance = instance;
      this.testIdentifier = testIdentifier;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof PolicyClaimKey)) {
        return false;
      }
      PolicyClaimKey that = (PolicyClaimKey) o;
      return instance == that.instance && Objects.equals(testIdentifier, that.testIdentifier);
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(instance) + Objects.hashCode(testIdentifier);
    }
  }

  private static final class PolicyClaims {
    final TestEventsHandler<TestSuiteDescriptor, ITestResult> handler;
    final ConcurrentHashMap<PolicyClaimKey, Boolean> suppressSubsequentFailures =
        new ConcurrentHashMap<>();

    PolicyClaims(TestEventsHandler<TestSuiteDescriptor, ITestResult> handler) {
      this.handler = handler;
    }
  }

  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public static volatile TestEventsHandler<TestSuiteDescriptor, ITestResult> TEST_EVENTS_HANDLER;

  private static final Object POLICY_CLAIMS_LOCK = new Object();
  private static volatile PolicyClaims POLICY_CLAIMS;

  private static ContextStore<ITestResult, DDTest> TEST_STORE;

  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification = "Holder class not exposed to application code; locking on its Class is safe")
  public static synchronized void setContextStore(ContextStore<ITestResult, DDTest> testStore) {
    if (TEST_STORE == null) {
      TEST_STORE = testStore;
    }
  }

  public static void start() {
    TestEventsHandler<TestSuiteDescriptor, ITestResult> handler =
        InstrumentationBridge.createTestEventsHandler(
            "testng", null, TEST_STORE, TestNGUtils.capabilities(TestNGUtils.getTestNGVersion()));
    synchronized (POLICY_CLAIMS_LOCK) {
      POLICY_CLAIMS = new PolicyClaims(handler);
      TEST_EVENTS_HANDLER = handler;
    }
  }

  public static ConcurrentHashMap<PolicyClaimKey, Boolean> getPolicyClaims(
      TestEventsHandler<TestSuiteDescriptor, ITestResult> handler) {
    PolicyClaims current = POLICY_CLAIMS;
    if (current != null && current.handler == handler) {
      return current.suppressSubsequentFailures;
    }
    synchronized (POLICY_CLAIMS_LOCK) {
      current = POLICY_CLAIMS;
      if (current == null || current.handler != handler) {
        current = new PolicyClaims(handler);
        POLICY_CLAIMS = current;
      }
      return current.suppressSubsequentFailures;
    }
  }

  public static boolean isTestInProgress(ITestResult result) {
    return TEST_STORE.get(result) != null;
  }

  /** Used by instrumentation tests */
  public static void stop() {
    TestEventsHandler<TestSuiteDescriptor, ITestResult> handler;
    synchronized (POLICY_CLAIMS_LOCK) {
      POLICY_CLAIMS = null;
      handler = TEST_EVENTS_HANDLER;
      TEST_EVENTS_HANDLER = null;
    }
    if (handler != null) {
      handler.close();
    }
  }

  private TestEventsHandlerHolder() {}
}
