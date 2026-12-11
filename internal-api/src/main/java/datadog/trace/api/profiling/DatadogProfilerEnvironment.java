package datadog.trace.api.profiling;

import static datadog.environment.JavaVirtualMachine.isJavaVersion;
import static datadog.environment.JavaVirtualMachine.isJavaVersionAtLeast;

import datadog.environment.JavaVirtualMachine;
import datadog.environment.OperatingSystem;
import datadog.environment.SystemProperties;

/** Where the Datadog profiler, the native profiling engine, can run. */
public final class DatadogProfilerEnvironment {
  private DatadogProfilerEnvironment() {}

  /**
   * Tells whether the JVM or OS never runs the Datadog profiler, whatever the configuration: old
   * non-LTS Java versions without important backports, and Windows, which has no binaries.
   *
   * @return whether the Datadog profiler is forced off
   */
  public static boolean isEnablementOverridden() {
    return OperatingSystem.isWindows()
        || isJavaVersion(18)
        || isJavaVersion(16)
        || isJavaVersion(15)
        || isJavaVersion(14)
        || isJavaVersion(13)
        || isJavaVersion(12)
        || isJavaVersion(10)
        || isJavaVersion(9);
  }

  /**
   * Tells whether the Datadog profiler is considered safe on this JVM, which enables it by default.
   *
   * @return whether the Datadog profiler is safe here
   */
  public static boolean isSafe() {
    if (!JavaVirtualMachine.isJ9() && isJavaVersion(8)) {
      String arch = SystemProperties.get("os.arch");
      if ("aarch64".equalsIgnoreCase(arch) || "arm64".equalsIgnoreCase(arch)) {
        return false;
      }
    }
    if (JavaVirtualMachine.isGraalVM()) {
      // let's be conservative about GraalVM and require opt-in from the users
      return false;
    }
    boolean result = false;
    if (JavaVirtualMachine.isJ9()) {
      // OpenJ9 will activate only JVMTI GetAllStackTraces based profiling which is safe
      result = true;
    } else {
      // JDK 18 is missing ASGCT fixes, so we can't use it
      if (!isJavaVersion(18)) {
        result =
            isJavaVersionAtLeast(17, 0, 5)
                || (isJavaVersion(11) && isJavaVersionAtLeast(11, 0, 17))
                || (isJavaVersion(8) && isJavaVersionAtLeast(8, 0, 352));
      }
    }
    return result;
  }
}
