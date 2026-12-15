package datadog.trace.instrumentation.junit5.execution;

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
    static final Object UNSAFE;
    static final Method ALLOCATE_INSTANCE;

    static {
      Object unsafe = null;
      Method allocateInstance = null;
      try {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe", false, null);
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        unsafe = theUnsafe.get(null);
        allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
      } catch (Throwable t) {
        log.debug(LogCollector.EXCLUDE_TELEMETRY, "sun.misc.Unsafe is unavailable", t);
      }
      UNSAFE = unsafe;
      ALLOCATE_INSTANCE = allocateInstance;
    }
  }

  private UnsafeUtils() {}

  static boolean isAvailable() {
    return UnsafeHolder.UNSAFE != null && UnsafeHolder.ALLOCATE_INSTANCE != null;
  }

  /**
   * Probes whether instances of {@code clazz} can be allocated and shallow-cloned via reflection.
   */
  static boolean canShallowClone(Class<?> clazz) {
    if (!isAvailable()) {
      return false;
    }
    try {
      Object sample = UnsafeHolder.ALLOCATE_INSTANCE.invoke(UnsafeHolder.UNSAFE, clazz);
      return tryShallowClone(sample) != null;
    } catch (Throwable t) {
      log.debug(LogCollector.EXCLUDE_TELEMETRY, "Cannot shallow-clone {}", clazz.getName(), t);
      return false;
    }
  }

  /**
   * Shallow-clones {@code original}, copying all non-static fields across its class hierarchy.
   * Returns {@code null} if {@code sun.misc.Unsafe} is unavailable or cloning fails (for example,
   * when JEP 500 denies final-field mutation or a module package is not open).
   */
  @Nullable
  @SuppressWarnings("unchecked")
  static <T> T tryShallowClone(@Nullable T original) {
    if (original == null || !isAvailable()) {
      return null;
    }
    try {
      Class<?> clazz = original.getClass();
      T clone = (T) UnsafeHolder.ALLOCATE_INSTANCE.invoke(UnsafeHolder.UNSAFE, clazz);
      while (clazz != null && clazz != Object.class) {
        cloneFields(clazz, original, clone);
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

  // Legacy JUnit 5 (< 5.13) / third-party engine fallback; gated behind a lazy JEP 500 probe.
  @SuppressForbidden
  private static void cloneFields(Class<?> clazz, Object original, Object clone) throws Exception {
    for (Field field : clazz.getDeclaredFields()) {
      if ((field.getModifiers() & Modifier.STATIC) != 0) {
        continue;
      }
      field.setAccessible(true);
      field.set(clone, field.get(original));
    }
  }
}
