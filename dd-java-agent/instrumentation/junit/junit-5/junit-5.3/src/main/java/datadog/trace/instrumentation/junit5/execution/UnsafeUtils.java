package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.telemetry.LogCollector;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scoped JUnit 5 fallback for shallow-cloning legacy or third-party test descriptors on engines
 * without a native copy API. Loads {@code sun.misc.Unsafe} reflectively so Muzzle does not reject
 * {@link JUnit5ExecutionInstrumentation} on runtimes without {@code jdk.unsupported}.
 */
final class UnsafeUtils {

  private static final Logger log = LoggerFactory.getLogger(UnsafeUtils.class);

  private static final class UnsafeHolder {
    static final Allocator INSTANCE = loadUnsafeAllocator();

    private static Allocator loadUnsafeAllocator() {
      try {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe", false, null);
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        return clazz -> allocateInstance.invoke(unsafe, clazz);
      } catch (Throwable t) {
        log.debug(LogCollector.EXCLUDE_TELEMETRY, "sun.misc.Unsafe is unavailable", t);
        return null;
      }
    }
  }

  @FunctionalInterface
  interface Allocator {
    Object allocateInstance(Class<?> clazz) throws Throwable;
  }

  @FunctionalInterface
  interface FieldCopier {
    void copyField(Field field, Object original, Object clone) throws Throwable;
  }

  private static final FieldCopier DEFAULT_FIELD_COPIER = UnsafeUtils::copyField;

  private UnsafeUtils() {}

  static boolean isAvailable() {
    return UnsafeHolder.INSTANCE != null;
  }

  /**
   * Tries to create a shallow clone of the provided object: another instance of the same class
   * whose non-static fields have the same values as the original (for reference fields that means
   * referring to the same objects).
   *
   * <p>Returns {@code null} if {@code sun.misc.Unsafe} is unavailable or cloning fails (for
   * example, when JEP 500 denies final-field mutation).
   */
  @Nullable
  static <T> T tryShallowClone(@Nullable T original) {
    return tryShallowClone(original, UnsafeHolder.INSTANCE, DEFAULT_FIELD_COPIER);
  }

  @VisibleForTesting
  @Nullable
  @SuppressWarnings("unchecked")
  static <T> T tryShallowClone(
      @Nullable T original, @Nullable Allocator allocator, FieldCopier fieldCopier) {
    if (original == null) {
      return null;
    }
    if (allocator == null) {
      log.debug(
          LogCollector.EXCLUDE_TELEMETRY,
          "sun.misc.Unsafe is unavailable, {} will not be cloned",
          original.getClass().getName());
      return null;
    }
    try {
      Class<?> clazz = original.getClass();
      T clone = (T) allocator.allocateInstance(clazz);
      if (clone == null) {
        return null;
      }

      while (clazz != null && clazz != Object.class) {
        cloneFields(clazz, original, clone, fieldCopier);
        clazz = clazz.getSuperclass();
      }
      return clone;
    } catch (Throwable t) {
      log.debug(
          LogCollector.EXCLUDE_TELEMETRY,
          "Error while cloning {}",
          original.getClass().getName(),
          t);
      return null;
    }
  }

  private static void cloneFields(
      Class<?> clazz, Object original, Object clone, FieldCopier fieldCopier) throws Throwable {
    for (Field field : clazz.getDeclaredFields()) {
      if ((field.getModifiers() & Modifier.STATIC) != 0) {
        continue;
      }
      fieldCopier.copyField(field, original, clone);
    }
  }

  // Legacy JUnit 5 (< 5.13) / third-party engine fallback; gated behind a lazy JEP 500 probe.
  @SuppressForbidden
  private static void copyField(Field field, Object original, Object clone) throws Exception {
    field.setAccessible(true);
    Object fieldValue = field.get(original);
    field.set(clone, fieldValue);
  }
}
