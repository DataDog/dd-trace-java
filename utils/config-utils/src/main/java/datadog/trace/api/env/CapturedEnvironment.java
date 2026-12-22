package datadog.trace.api.env;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.config.GeneralConfig;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.config.inversion.ConfigHelper;
import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * The {@code CapturedEnvironment} instance keeps those {@code Config} values which are platform
 * dependant. Notice that this class must be considered internal. You should not depend on it
 * directly.
 */
public class CapturedEnvironment {

  public static class ProcessInfo {
    public String mainClass;
    public File jarFile;

    public ProcessInfo() {
      String jarName = JavaVirtualMachine.getJarFile();
      jarFile = jarName == null ? null : new File(jarName);
      mainClass = JavaVirtualMachine.getMainClass();
    }

    ProcessInfo(String mainClass, File jarFile) {
      this.mainClass = mainClass;
      this.jarFile = jarFile;
    }
  }

  private static final CapturedEnvironment INSTANCE = new CapturedEnvironment();

  private final Map<String, String> properties;
  private ProcessInfo processInfo;

  private CapturedEnvironment() {
    properties = new HashMap<>();
    processInfo = new ProcessInfo();
    properties.put(GeneralConfig.SERVICE_NAME, autodetectServiceName());
  }

  public Map<String, String> getProperties() {
    return properties;
  }

  public ProcessInfo getProcessInfo() {
    return processInfo;
  }

  /**
   * Replaces the details of the native-image builder with those of the application being built.
   *
   * @param builderArgs the arguments passed to the native-image builder
   */
  public void captureNativeImageArgs(final Iterable<String> builderArgs) {
    for (final String arg : builderArgs) {
      final String imageName = hostedOption(arg, "-H:Name");
      if (imageName != null) {
        properties.put(GeneralConfig.SERVICE_NAME, imageName);
      }
      final String mainClass = hostedOption(arg, "-H:Class");
      if (mainClass != null) {
        processInfo = new ProcessInfo(mainClass, null);
      }
    }
  }

  /**
   * Returns the value of {@code arg} if it sets {@code option}, otherwise {@code null}. GraalVM may
   * record where an option came from: {@code -H:Name@explicit image name=app}.
   */
  private static String hostedOption(final String arg, final String option) {
    if (!arg.startsWith(option + "=") && !arg.startsWith(option + "@")) {
      return null;
    }
    final int separator = arg.indexOf('=');
    return separator < 0 || separator == arg.length() - 1 ? null : arg.substring(separator + 1);
  }

  @VisibleForTesting
  static void useFixedEnv(final Map<String, String> props) {
    INSTANCE.properties.clear();
    INSTANCE.properties.putAll(props);
  }

  @VisibleForTesting
  static void useFixedProcessInfo(final ProcessInfo processInfo) {
    INSTANCE.processInfo = processInfo;
  }

  /**
   * Returns autodetected service name based on the java process command line. Typically, the
   * autodetection will return either the JAR filename or the java main class.
   */
  private String autodetectServiceName() {
    String inAas = ConfigHelper.env("DD_AZURE_APP_SERVICES");
    String siteName = ConfigHelper.env("WEBSITE_SITE_NAME");

    if (("true".equalsIgnoreCase(inAas) || "1".equals(inAas)) && siteName != null) {
      return siteName;
    }

    // preserve the original logic that is case sensitive on the .jar extension
    if (processInfo.jarFile != null && processInfo.jarFile.getName().endsWith(".jar")) {
      return processInfo.jarFile.getName().replace(".jar", "");
    } else {
      return processInfo.mainClass;
    }
  }

  public static CapturedEnvironment get() {
    return INSTANCE;
  }
}
