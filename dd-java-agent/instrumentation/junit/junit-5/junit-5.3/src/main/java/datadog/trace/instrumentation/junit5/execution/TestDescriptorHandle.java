package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.junit.platform.commons.util.ClassLoaderUtils;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;

public class TestDescriptorHandle {

  private static final MethodHandles METHOD_HANDLES =
      new MethodHandles(ClassLoaderUtils.getDefaultClassLoader());

  private static final String JUPITER_TEST_DESCRIPTOR =
      "org.junit.jupiter.engine.descriptor.JupiterTestDescriptor";
  private static final Class<?> JUPITER_TEST_DESCRIPTOR_CLASS =
      JUnitPlatformUtils.loadClass(JUPITER_TEST_DESCRIPTOR);

  /** {@code JupiterTestDescriptor#withUniqueId(UnaryOperator<UniqueId>)} (5.13+) */
  private static final MethodHandle WITH_UNIQUE_ID =
      METHOD_HANDLES.method(JUPITER_TEST_DESCRIPTOR, "withUniqueId", UnaryOperator.class);

  private TestDescriptorHandle() {}

  /** Rebuild a leaf before JUnit clears the invocation context or dynamic test during execution. */
  @Nullable
  public static TestDescriptor copyForRetry(TestDescriptor original, UniqueId retryId) {
    TestDescriptor copy;
    if (JUPITER_TEST_DESCRIPTOR_CLASS != null
        && JUPITER_TEST_DESCRIPTOR_CLASS.isInstance(original)) {
      // withUniqueId calls the template's display name provider again, which can change the
      // parameters reported for the same invocation. Reuse the name computed at discovery.
      if (WITH_UNIQUE_ID == null
          || JupiterDescriptorConstructor.TEMPLATE.equals(original.getClass().getName())) {
        copy = JupiterDescriptorConstructor.copy(original, retryId);
      } else {
        copy =
            METHOD_HANDLES.invoke(
                WITH_UNIQUE_ID, original, (UnaryOperator<UniqueId>) id -> retryId);
      }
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
