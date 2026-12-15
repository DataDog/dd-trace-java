package datadog.trace.instrumentation.junit5.execution;

import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;

/**
 * Builds a re-executable copy of a leaf test descriptor carrying a new unique id, <b>without
 * mutating final fields</b> (JEP 500).
 */
public interface RetryDescriptorFactory {

  /**
   * Cheap check for whether this factory can reconstruct a retry copy of {@code original} without
   * mutating final fields.
   */
  default boolean canCopy(TestDescriptor original) {
    return true;
  }

  /**
   * @return a reconstructed, re-executable copy with {@code newId}, or {@code null} if the
   *     descriptor cannot be reconstructed.
   */
  @Nullable
  TestDescriptor copy(TestDescriptor original, UniqueId newId);
}
