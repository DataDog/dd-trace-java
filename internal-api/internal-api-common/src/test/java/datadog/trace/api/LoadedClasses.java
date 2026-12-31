package datadog.trace.api;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import java.lang.reflect.Method;

/**
 * Test helper for checking which store classes a configuration loads.
 */
final class LoadedClasses {
  private LoadedClasses() {
  }

  /**
   * Whether {@code className} has been loaded by TagMap's class loader, without loading it. Skips
   * the calling test on a JVM that doesn't allow the reflective lookup.
   */
  static boolean isLoaded(String className) {
    Method findLoadedClass;
    try {
      findLoadedClass = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
      findLoadedClass.setAccessible(true);
    } catch (RuntimeException | NoSuchMethodException e) {
      assumeTrue(false, "cannot inspect loaded classes on this JVM: " + e);
      return false;
    }
    try {
      return findLoadedClass.invoke(TagMap.class.getClassLoader(), className) != null;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
