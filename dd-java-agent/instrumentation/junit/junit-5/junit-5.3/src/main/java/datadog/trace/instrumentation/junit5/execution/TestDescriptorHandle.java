package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.junit.platform.commons.util.ClassLoaderUtils;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TestDescriptorHandle {

  private static final Logger LOGGER = LoggerFactory.getLogger(TestDescriptorHandle.class);

  private static final MethodHandles METHOD_HANDLES =
      new MethodHandles(ClassLoaderUtils.getDefaultClassLoader());

  private static final String JUPITER_TEST_DESCRIPTOR =
      "org.junit.jupiter.engine.descriptor.JupiterTestDescriptor";
  private static final Class<?> JUPITER_TEST_DESCRIPTOR_CLASS =
      JUnitPlatformUtils.loadClass(JUPITER_TEST_DESCRIPTOR);

  /** {@code JupiterTestDescriptor#copyIncludingDescendants(UnaryOperator<UniqueId>)} (5.13+) */
  private static final MethodHandle COPY_INCLUDING_DESCENDANTS =
      METHOD_HANDLES.method(
          JUPITER_TEST_DESCRIPTOR, "copyIncludingDescendants", UnaryOperator.class);

  private static volatile boolean legacyProbeExecuted;

  /**
   * Lazily probes JVM-wide {@code Unsafe} and {@code AbstractTestDescriptor.uniqueId} final-field
   * mutation support once, only when a descriptor reaches the legacy fallback path.
   */
  private static final class LegacyProbe {
    static final MethodHandle UNIQUE_ID_SETTER = probeUniqueIdSetter();

    private static MethodHandle probeUniqueIdSetter() {
      legacyProbeExecuted = true;
      if (!UnsafeUtils.isAvailable()) {
        return null;
      }
      MethodHandle setter =
          METHOD_HANDLES.privateFieldSetter(AbstractTestDescriptor.class, "uniqueId");
      if (setter == null) {
        return null;
      }
      try {
        UniqueId probeId = UniqueId.forEngine("dd-probe");
        AbstractTestDescriptor sample =
            new AbstractTestDescriptor(probeId, "probe") {
              @Override
              public Type getType() {
                return Type.TEST;
              }
            };
        TestDescriptor clone = UnsafeUtils.tryShallowClone(sample);
        if (clone == null || clone == sample) {
          return null;
        }
        setter.invoke(clone, probeId);
        return setter;
      } catch (Throwable t) {
        LOGGER.debug(
            LogCollector.EXCLUDE_TELEMETRY,
            "Final-field mutation on AbstractTestDescriptor.uniqueId is not permitted",
            t);
        return null;
      }
    }
  }

  /**
   * Per-descriptor-class cloneability cache so an uncloneable third-party descriptor (e.g. one with
   * private fields in a non-open named module) does not disable legacy retries for other cloneable
   * descriptor classes.
   */
  private static final ClassValue<Boolean> CLONEABLE_DESCRIPTOR_CLASSES =
      new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
          return UnsafeUtils.canShallowClone(type);
        }
      };

  public static final class MuzzleHelper {
    public static Collection<? extends Reference> compileReferences() {
      return Collections.singletonList(
          new Reference.Builder(AbstractTestDescriptor.class.getName())
              .withField(new String[0], 0, "uniqueId", "Lorg/junit/platform/engine/UniqueId;")
              .build());
    }
  }

  @Nullable private final TestDescriptor testDescriptor;

  public TestDescriptorHandle(TestDescriptor testDescriptor) {
    /*
     * We're copying the descriptor to preserve its original state:
     * JUnit will modify some of its fields during and after test execution
     * (one example is parameterized test descriptor,
     * whose invocation context is overwritten with null).
     * The snapshot is taken before the first execution so that every retry
     * can be derived from the pristine state.
     */
    this.testDescriptor = copy(testDescriptor, UnaryOperator.identity());
  }

  /**
   * Returns whether retry copies can be created for {@code testDescriptor}. Checks Jupiter 5.13+
   * {@code copyIncludingDescendants} and registered per-engine factories first without triggering
   * the legacy {@code Unsafe}/JEP 500 probe.
   */
  public static boolean canCopy(@Nullable TestDescriptor testDescriptor) {
    if (testDescriptor == null) {
      return false;
    }
    if (hasJupiterCopy(testDescriptor)) {
      return true;
    }
    RetryDescriptorFactory factory =
        RetryDescriptorFactories.forEngine(JUnitPlatformUtils.getEngineId(testDescriptor));
    if (factory != null && factory.canCopy(testDescriptor)) {
      return true;
    }
    return isLegacyCopySupported(testDescriptor);
  }

  @Nullable
  public TestDescriptor withIdSuffix(Map<String, Object> suffices) {
    if (testDescriptor == null) {
      return null;
    }
    return copy(
        testDescriptor,
        id -> {
          UniqueId updatedId = id;
          for (Map.Entry<String, Object> e : suffices.entrySet()) {
            updatedId = updatedId.append(e.getKey(), String.valueOf(e.getValue()));
          }
          return updatedId;
        });
  }

  private static boolean hasJupiterCopy(TestDescriptor testDescriptor) {
    return COPY_INCLUDING_DESCENDANTS != null
        && JUPITER_TEST_DESCRIPTOR_CLASS != null
        && JUPITER_TEST_DESCRIPTOR_CLASS.isInstance(testDescriptor);
  }

  @Nullable
  private static TestDescriptor copy(
      TestDescriptor testDescriptor, UnaryOperator<UniqueId> idTransform) {
    if (hasJupiterCopy(testDescriptor)) {
      TestDescriptor copy =
          METHOD_HANDLES.invoke(COPY_INCLUDING_DESCENDANTS, testDescriptor, idTransform);
      if (copy != null) {
        // copyIncludingDescendants returns a detached copy so we link it back to its suite
        if (copy instanceof AbstractTestDescriptor) {
          ((AbstractTestDescriptor) copy).setParent(testDescriptor.getParent().orElse(null));
        }
        return copy;
      }
    }

    // per-engine reconstruction (Spock, Cucumber)
    RetryDescriptorFactory factory =
        RetryDescriptorFactories.forEngine(JUnitPlatformUtils.getEngineId(testDescriptor));
    if (factory != null) {
      TestDescriptor copy = factory.copy(testDescriptor, idTransform);
      if (copy != null) {
        // reconstructed descriptors are detached, so we link them back to the original's suite
        if (copy instanceof AbstractTestDescriptor) {
          ((AbstractTestDescriptor) copy).setParent(testDescriptor.getParent().orElse(null));
        }
        return copy;
      }
    }
    return legacyCopy(testDescriptor, idTransform);
  }

  /**
   * Fallback for engines without {@code copyIncludingDescendants} or a registered factory:
   * shallow-clone the descriptor and overwrite the cloned final {@code uniqueId} field by
   * reflection. Returns {@code null} when unavailable or denied by JEP 500.
   */
  @Nullable
  private static TestDescriptor legacyCopy(
      TestDescriptor testDescriptor, UnaryOperator<UniqueId> idTransform) {
    if (!isLegacyCopySupported(testDescriptor)) {
      return null;
    }
    TestDescriptor descriptorClone = UnsafeUtils.tryShallowClone(testDescriptor);
    if (descriptorClone == null) {
      return null;
    }
    UniqueId updatedId = idTransform.apply(testDescriptor.getUniqueId());
    if (!updatedId.equals(testDescriptor.getUniqueId())) {
      try {
        LegacyProbe.UNIQUE_ID_SETTER.invoke(descriptorClone, updatedId);
      } catch (Throwable t) {
        LOGGER.debug(
            LogCollector.EXCLUDE_TELEMETRY,
            "Could not update uniqueId on cloned descriptor {}",
            testDescriptor.getClass().getName(),
            t);
        return null;
      }
    }
    return descriptorClone;
  }

  private static boolean isLegacyCopySupported(TestDescriptor descriptor) {
    return descriptor instanceof AbstractTestDescriptor
        && isLegacyDescriptorClassSupported(descriptor.getClass());
  }

  static boolean isLegacyDescriptorClassSupported(Class<?> descriptorClass) {
    return LegacyProbe.UNIQUE_ID_SETTER != null
        && CLONEABLE_DESCRIPTOR_CLASSES.get(descriptorClass);
  }

  @VisibleForTesting
  public static boolean isLegacyProbeExecuted() {
    return legacyProbeExecuted;
  }
}
