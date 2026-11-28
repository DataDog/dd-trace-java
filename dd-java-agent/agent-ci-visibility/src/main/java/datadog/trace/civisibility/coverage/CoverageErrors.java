package datadog.trace.civisibility.coverage;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs the errors that per-test code coverage caught so that they could not affect the test: the
 * first error of each class in the JVM, with its stack trace. The callers count every error.
 */
public final class CoverageErrors {

  private static final Logger log = LoggerFactory.getLogger(CoverageErrors.class);

  /** The names of the error classes already logged. Names, so that no class loader is kept. */
  private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();

  private CoverageErrors() {}

  /**
   * Logs the error if it is the first of its class. Never throws.
   *
   * @param action what failed, such as "report code coverage"
   * @param test the test whose coverage is dropped
   * @return whether the error was logged
   */
  public static boolean log(String action, Object test, Throwable error) {
    try {
      String errorClass = error.getClass().getName();
      if (!LOGGED.add(errorClass)) {
        return false;
      }
      log.warn(
          "Could not {} for {}: the test is not affected, but its coverage is dropped."
              + " Later {} errors of code coverage are counted, not logged",
          action,
          test,
          errorClass,
          error);
      return true;
    } catch (Throwable ignored) {
      // logging must not affect the test either
      return false;
    }
  }
}
