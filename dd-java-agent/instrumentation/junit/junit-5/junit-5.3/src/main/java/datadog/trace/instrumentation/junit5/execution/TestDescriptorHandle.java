package datadog.trace.instrumentation.junit5.execution;

import static datadog.trace.api.civisibility.NoAutoRetry.TAG;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.NoAutoRetry;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.execution.TestAutomationExclusion;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;

public class TestDescriptorHandle {
  private static final Class<?> JUPITER_TEST_DESCRIPTOR_CLASS =
      JUnitPlatformUtils.loadClass("org.junit.jupiter.engine.descriptor.JupiterTestDescriptor");
  @Nullable
  private final TestDescriptor testDescriptor;

  public TestDescriptorHandle(TestDescriptor testDescriptor) {
    /*
     * We're copying the descriptor to preserve its original state:
     * JUnit will modify some of its fields during and after test execution
     * (for example, parameterized test descriptors clear invocationContext and
     * dynamic test descriptors clear dynamicTest in after()).
     * The snapshot is taken before the first execution so that every retry
     * can be derived from the pristine state.
     */
    this.testDescriptor = copy(testDescriptor, testDescriptor.getUniqueId());
  }

  /**
   * Cheap check for whether retry copies can be reconstructed for {@code testDescriptor} without
   * mutating final fields.
   */
  public static boolean canCopy(@Nullable TestDescriptor testDescriptor) {
    if (testDescriptor == null) {
      return false;
    }
    if (JUPITER_TEST_DESCRIPTOR_CLASS != null
        && JUPITER_TEST_DESCRIPTOR_CLASS.isInstance(testDescriptor)) {
      return JupiterDescriptorConstructor.canCopy(testDescriptor);
    }
    RetryDescriptorFactory factory =
        RetryDescriptorFactories.forEngine(JUnitPlatformUtils.getEngineId(testDescriptor));
    return factory != null && factory.canCopy(testDescriptor);
  }

  /**
   * Returns whether the pre-execution pristine snapshot was successfully captured.
   */
  public boolean isValid() {
    return testDescriptor != null;
  }

  /**
   * Returns a local copy of {@code testTags} containing {@link NoAutoRetry#TAG} so retry policies
   * are skipped without mutating the original tag collection or polluting span tags.
   */
  public static Collection<String> withNoAutoRetryTag(Collection<String> testTags) {
    if (testTags.contains(TAG)) {
      return testTags;
    }
    List<String> degradedTags = new ArrayList<>(testTags.size() + 1);
    degradedTags.addAll(testTags);
    degradedTags.add(TAG);
    return degradedTags;
  }

  /**
   * Returns whether calling {@link TestEventsHandler#executionPolicy} with {@code testTags} could
   * consume an Early Flake Detection allowance before returning.
   *
   * <p>{@code ExecutionStrategy#executionPriority} returns 300 for new tests and 200 for modified
   * tests (and {@code <= 100} otherwise) with no counter side effects, matching the {@code isNew ||
   * isModified} gate of Early Flake Detection.
   */
  public static boolean mayConsumeEarlyFlakeDetectionAllowance(
      TestEventsHandler<TestDescriptor, TestDescriptor> handler,
      TestIdentifier testIdentifier,
      TestSourceData testSource,
      Collection<String> testTags
  ) {
    if (!Config.get().isCiVisibilityEarlyFlakeDetectionEnabled()) {
      return false;
    }
    if (TestAutomationExclusion.NO_AUTO_RETRY.isDeclared(testSource, testTags)) {
      return false;
    }
    for (String tag : testTags) {
      if (tag != null && tag.endsWith(CIConstants.Tags.EFD_DISABLE_TAG)) {
        return false;
      }
    }
    return handler.executionPriority(testIdentifier, testSource) >= 200;
  }

  @Nullable
  public TestDescriptor withIdSuffix(Map<String, Object> suffices) {
    if (testDescriptor == null) {
      return null;
    }
    UniqueId updatedId = testDescriptor.getUniqueId();
    for (Map.Entry<String, Object> e : suffices.entrySet()) {
      updatedId = updatedId.append(e.getKey(), String.valueOf(e.getValue()));
    }
    return copy(testDescriptor, updatedId);
  }

  @Nullable
  private static TestDescriptor copy(TestDescriptor original, UniqueId retryId) {
    TestDescriptor copy;
    if (JUPITER_TEST_DESCRIPTOR_CLASS != null
        && JUPITER_TEST_DESCRIPTOR_CLASS.isInstance(original)) {
      copy = JupiterDescriptorConstructor.copy(original, retryId);
    } else {
      RetryDescriptorFactory factory =
          RetryDescriptorFactories.forEngine(JUnitPlatformUtils.getEngineId(original));
      copy = factory != null ? factory.copy(original, retryId) : null;
    }
    if (copy != null) {
      // Reconstructed descriptors are detached, so link them back to the original's suite.
      copy.setParent(original.getParent().orElse(null));
    }
    return copy;
  }
}
