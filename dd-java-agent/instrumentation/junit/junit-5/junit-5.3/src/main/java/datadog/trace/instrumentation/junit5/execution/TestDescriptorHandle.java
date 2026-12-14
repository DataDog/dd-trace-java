package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;

public class TestDescriptorHandle {

  private static final Class<?> JUPITER_TEST_DESCRIPTOR_CLASS =
      JUnitPlatformUtils.loadClass("org.junit.jupiter.engine.descriptor.JupiterTestDescriptor");

  private TestDescriptorHandle() {}

  /** Rebuild a leaf before JUnit clears the invocation context or dynamic test during execution. */
  @Nullable
  public static TestDescriptor copyForRetry(TestDescriptor original, UniqueId retryId) {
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
      copy.setParent(original.getParent().orElse(null));
    }
    return copy;
  }
}
