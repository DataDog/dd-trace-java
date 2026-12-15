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

  // Legacy fallback used when copyIncludingDescendants and per-engine factories are unavailable.
  // Lazily probed and cached once so modern JUnit 5.13+/Spock/Cucumber incur zero JEP 500 warnings.
  private static final Object LEGACY_PROBE_LOCK = new Object();
  private static volatile MethodHandle uniqueIdSetter;
  private static volatile Boolean legacyCopySupported;
  @VisibleForTesting static volatile Boolean legacyCopySupportedOverride;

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
   * the legacy {@code Unsafe}/JEP 500 probe; only descriptors that actually need the legacy
   * fallback trigger the lazy once-cached probe.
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
    return testDescriptor instanceof AbstractTestDescriptor
        && isLegacyCopySupported(testDescriptor);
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
    if (!(testDescriptor instanceof AbstractTestDescriptor)
        || !isLegacyCopySupported(testDescriptor)) {
      return null;
    }
    TestDescriptor descriptorClone = UnsafeUtils.tryShallowClone(testDescriptor);
    if (descriptorClone == null) {
      return null;
    }
    UniqueId updatedId = idTransform.apply(testDescriptor.getUniqueId());
    if (!updatedId.equals(testDescriptor.getUniqueId())) {
      MethodHandle setter = getOrResolveUniqueIdSetter();
      if (setter == null) {
        return null;
      }
      try {
        setter.invoke(descriptorClone, updatedId);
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

  @Nullable
  private static MethodHandle getOrResolveUniqueIdSetter() {
    MethodHandle setter = uniqueIdSetter;
    if (setter == null) {
      setter = METHOD_HANDLES.privateFieldSetter(AbstractTestDescriptor.class, "uniqueId");
      uniqueIdSetter = setter;
    }
    return setter;
  }

  private static boolean isLegacyCopySupported(TestDescriptor sample) {
    Boolean override = legacyCopySupportedOverride;
    if (override != null) {
      return override;
    }
    Boolean supported = legacyCopySupported;
    if (supported == null) {
      synchronized (LEGACY_PROBE_LOCK) {
        supported = legacyCopySupported;
        if (supported == null) {
          supported = probeLegacyCopy(sample);
          legacyCopySupported = supported;
        }
      }
    }
    return supported;
  }

  private static boolean probeLegacyCopy(TestDescriptor sample) {
    if (!UnsafeUtils.isAvailable()) {
      return false;
    }
    MethodHandle setter =
        METHOD_HANDLES.privateFieldSetter(AbstractTestDescriptor.class, "uniqueId");
    if (setter == null) {
      return false;
    }
    TestDescriptor clone = UnsafeUtils.tryShallowClone(sample);
    if (clone == null || clone == sample) {
      return false;
    }
    try {
      setter.invoke(clone, sample.getUniqueId());
    } catch (Throwable t) {
      LOGGER.debug(
          LogCollector.EXCLUDE_TELEMETRY,
          "Final-field mutation on AbstractTestDescriptor.uniqueId is not permitted",
          t);
      return false;
    }
    uniqueIdSetter = setter;
    return true;
  }

  @VisibleForTesting
  public static boolean isLegacyProbeExecuted() {
    return legacyCopySupported != null;
  }

  @VisibleForTesting
  public static void setLegacyCopySupportedForTesting(@Nullable Boolean supported) {
    legacyCopySupportedOverride = supported;
  }

  @VisibleForTesting
  public static void resetLegacyProbeForTesting() {
    synchronized (LEGACY_PROBE_LOCK) {
      legacyCopySupported = null;
      uniqueIdSetter = null;
      legacyCopySupportedOverride = null;
    }
  }
}
