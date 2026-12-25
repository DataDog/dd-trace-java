package datadog.trace.instrumentation.testng;

import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.bootstrap.ContextStore;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import org.testng.ITestContext;
import org.testng.ITestResult;

public abstract class TestEventsHandlerHolder {

  private static final class ContextClaimKey extends WeakReference<ITestContext> {
    private final int hashCode;

    ContextClaimKey(ITestContext context, @Nullable ReferenceQueue<ITestContext> queue) {
      super(context, queue);
      this.hashCode = System.identityHashCode(context);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof ContextClaimKey)) {
        return false;
      }
      ITestContext thisContext = get();
      ITestContext thatContext = ((ContextClaimKey) o).get();
      return thisContext != null && thisContext == thatContext;
    }

    @Override
    public int hashCode() {
      return hashCode;
    }
  }

  private static final class PolicyClaimKey extends WeakReference<Object> {
    private final boolean hasInstance;
    private final TestIdentifier testIdentifier;
    private final int hashCode;

    PolicyClaimKey(
        @Nullable Object instance,
        TestIdentifier testIdentifier,
        @Nullable ReferenceQueue<Object> queue) {
      super(instance, instance != null ? queue : null);
      this.hasInstance = instance != null;
      this.testIdentifier = testIdentifier;
      this.hashCode = 31 * System.identityHashCode(instance) + Objects.hashCode(testIdentifier);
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
      if (hasInstance != that.hasInstance) {
        return false;
      }
      if (!hasInstance) {
        return Objects.equals(testIdentifier, that.testIdentifier);
      }
      Object thisInstance = get();
      Object thatInstance = that.get();
      return thisInstance != null
          && thisInstance == thatInstance
          && Objects.equals(testIdentifier, that.testIdentifier);
    }

    @Override
    public int hashCode() {
      return hashCode;
    }
  }

  private enum ClaimedSuppression {
    SUPPRESS,
    NO_SUPPRESS
  }

  private static final class PolicyClaims {
    @Nullable final TestEventsHandler<TestSuiteDescriptor, ITestResult> handler;
    private final ReferenceQueue<Object> staleInstances = new ReferenceQueue<>();
    private final ConcurrentHashMap<PolicyClaimKey, ClaimedSuppression> suppressSubsequentFailures =
        new ConcurrentHashMap<>();

    PolicyClaims(@Nullable TestEventsHandler<TestSuiteDescriptor, ITestResult> handler) {
      this.handler = handler;
    }

    void expungeStaleEntries() {
      Reference<?> stale;
      while ((stale = staleInstances.poll()) != null) {
        suppressSubsequentFailures.remove(stale);
      }
    }

    TestExecutionPolicy claim(
        @Nullable Object instance,
        TestIdentifier testIdentifier,
        Supplier<TestExecutionPolicy> policySupplier,
        Function<Boolean, TestExecutionPolicy> postRetryPolicyFactory) {
      expungeStaleEntries();
      ClaimedSuppression existing =
          suppressSubsequentFailures.get(new PolicyClaimKey(instance, testIdentifier, null));
      if (existing != null) {
        return postRetryPolicyFactory.apply(existing == ClaimedSuppression.SUPPRESS);
      }
      PolicyClaimKey claimKey = new PolicyClaimKey(instance, testIdentifier, staleInstances);
      TestExecutionPolicy[] claimed = new TestExecutionPolicy[1];
      ClaimedSuppression suppress =
          suppressSubsequentFailures.compute(
              claimKey,
              (key, existingSuppress) -> {
                if (existingSuppress != null) {
                  return existingSuppress;
                }
                TestExecutionPolicy policy = policySupplier.get();
                claimed[0] = policy;
                if (!policy.claimOncePerTestIdentity()) {
                  return null;
                }
                return policy.suppressFailuresOnLastExecution()
                    ? ClaimedSuppression.SUPPRESS
                    : ClaimedSuppression.NO_SUPPRESS;
              });
      if (claimed[0] != null) {
        return claimed[0];
      }
      return postRetryPolicyFactory.apply(suppress == ClaimedSuppression.SUPPRESS);
    }

    void clear() {
      suppressSubsequentFailures.clear();
      while (staleInstances.poll() != null) {
        // drain stale references
      }
    }
  }

  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public static volatile TestEventsHandler<TestSuiteDescriptor, ITestResult> TEST_EVENTS_HANDLER;

  private static final Object POLICY_CLAIMS_LOCK = new Object();
  private static volatile PolicyClaims POLICY_CLAIMS;

  private static final ReferenceQueue<ITestContext> STALE_CONTEXTS = new ReferenceQueue<>();
  private static final ConcurrentHashMap<ContextClaimKey, PolicyClaims> CONTEXT_POLICY_CLAIMS =
      new ConcurrentHashMap<>();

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

  private static void expungeStaleContexts() {
    Reference<?> stale;
    while ((stale = STALE_CONTEXTS.poll()) != null) {
      PolicyClaims removed = CONTEXT_POLICY_CLAIMS.remove(stale);
      if (removed != null) {
        removed.clear();
      }
    }
  }

  private static PolicyClaims getPolicyClaims(
      TestEventsHandler<TestSuiteDescriptor, ITestResult> handler,
      @Nullable ITestContext testContext) {
    if (testContext != null) {
      expungeStaleContexts();
      PolicyClaims existing = CONTEXT_POLICY_CLAIMS.get(new ContextClaimKey(testContext, null));
      if (existing != null) {
        return existing;
      }
      return CONTEXT_POLICY_CLAIMS.computeIfAbsent(
          new ContextClaimKey(testContext, STALE_CONTEXTS), key -> new PolicyClaims(null));
    }
    PolicyClaims current = POLICY_CLAIMS;
    if (current != null && current.handler == handler) {
      return current;
    }
    synchronized (POLICY_CLAIMS_LOCK) {
      current = POLICY_CLAIMS;
      if (current == null || current.handler != handler) {
        current = new PolicyClaims(handler);
        POLICY_CLAIMS = current;
      }
      return current;
    }
  }

  public static TestExecutionPolicy claimExecutionPolicy(
      TestEventsHandler<TestSuiteDescriptor, ITestResult> handler,
      @Nullable ITestContext testContext,
      @Nullable Object instance,
      TestIdentifier testIdentifier,
      Supplier<TestExecutionPolicy> policySupplier,
      Function<Boolean, TestExecutionPolicy> postRetryPolicyFactory) {
    return getPolicyClaims(handler, testContext)
        .claim(instance, testIdentifier, policySupplier, postRetryPolicyFactory);
  }

  public static void clearPolicyClaims(@Nullable ITestContext testContext) {
    expungeStaleContexts();
    if (testContext == null) {
      return;
    }
    PolicyClaims removed = CONTEXT_POLICY_CLAIMS.remove(new ContextClaimKey(testContext, null));
    if (removed != null) {
      removed.clear();
    }
  }

  public static boolean isTestInProgress(ITestResult result) {
    return TEST_STORE.get(result) != null;
  }

  /** Used by instrumentation tests */
  public static void stop() {
    TestEventsHandler<TestSuiteDescriptor, ITestResult> handler;
    PolicyClaims cleared;
    synchronized (POLICY_CLAIMS_LOCK) {
      cleared = POLICY_CLAIMS;
      POLICY_CLAIMS = null;
      handler = TEST_EVENTS_HANDLER;
      TEST_EVENTS_HANDLER = null;
    }
    if (cleared != null) {
      cleared.clear();
    }
    for (ContextClaimKey key : CONTEXT_POLICY_CLAIMS.keySet()) {
      PolicyClaims removed = CONTEXT_POLICY_CLAIMS.remove(key);
      if (removed != null) {
        removed.clear();
      }
    }
    while (STALE_CONTEXTS.poll() != null) {
      // drain stale context references
    }
    if (handler != null) {
      handler.close();
    }
  }

  private TestEventsHandlerHolder() {}
}
