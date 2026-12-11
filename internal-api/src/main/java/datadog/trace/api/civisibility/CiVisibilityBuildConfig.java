package datadog.trace.api.civisibility;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The CI Visibility build system settings: the Gradle and Maven instrumentations, the configuration
 * of the child JVMs that run the tests, the compiler plugin and JaCoCo injection, and the signal
 * server that the child JVMs report to. The build system instrumentation switch decides which
 * instrumentations are applied, so it is build-time.
 */
@ConfigGroup
public abstract class CiVisibilityBuildConfig {
  private static final String DEFAULT_JACOCO_PLUGIN_VERSION = "0.8.16";

  /** The key of the CI Visibility build system settings, to load them from a config. */
  public static final ConfigGroupKey<CiVisibilityBuildConfig> CI_VISIBILITY_BUILD_CONFIG_DESC =
      CiVisibilityBuildConfigDescriptor.INSTANCE;

  /**
   * Tells whether the build systems are instrumented.
   *
   * @return whether the build system instrumentation is enabled
   */
  @ConfigKey(value = "DD_CIVISIBILITY_BUILD_INSTRUMENTATION_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean buildInstrumentationEnabled();

  /**
   * Returns the URI of the agent JAR, which the agent sets when CI Visibility is enabled.
   *
   * @return the URI, or {@code null} if unset
   */
  @ConfigKey("DD_CIVISIBILITY_AGENT_JAR_URI")
  @Nullable
  public abstract String agentJarUri();

  /**
   * Tells whether the build systems are configured to run the tests with the tracer.
   *
   * @return whether the automatic configuration is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_AUTO_CONFIGURATION_ENABLED")
  public abstract boolean autoConfigurationEnabled();

  /**
   * Returns the arguments added to the child JVMs that run the tests.
   *
   * @return the arguments, or {@code null} for none
   */
  @ConfigKey("DD_CIVISIBILITY_ADDITIONAL_CHILD_PROCESS_JVM_ARGS")
  @Nullable
  public abstract String additionalChildProcessJvmArgs();

  /**
   * Tells whether the build systems are configured to apply the compiler plugin.
   *
   * @return whether the compiler plugin automatic configuration is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_COMPILER_PLUGIN_AUTO_CONFIGURATION_ENABLED")
  public abstract boolean compilerPluginAutoConfigurationEnabled();

  /**
   * Returns the version of the compiler plugin that the build systems apply.
   *
   * @return the version
   */
  @ConfigKey("DD_CIVISIBILITY_COMPILER_PLUGIN_VERSION")
  public abstract String compilerPluginVersion();

  // TODO(CFG-26) Tell from the group whether the version is set, and bind the declared default.
  @ConfigKey(value = "DD_CIVISIBILITY_JACOCO_PLUGIN_VERSION", defaultMethod = "noVersion")
  @Nullable
  abstract String configuredJacocoPluginVersion();

  /**
   * Returns the Gradle source sets whose classes the coverage covers.
   *
   * @return the source set names
   */
  @ConfigKey("DD_CIVISIBILITY_GRADLE_SOURCESETS")
  public abstract List<String> gradleSourceSets();

  /**
   * Tells whether the Gradle dependency verification accepts the injected dependencies.
   *
   * @return whether the dependency verification support is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_GRADLE_DEPENDENCY_VERIFICATION_ENABLED")
  public abstract boolean gradleDependencyVerificationEnabled();

  /**
   * Returns the port the child JVMs that run the tests listen to for a debugger.
   *
   * @return the port, or {@code null} for no debugger
   */
  @ConfigKey("DD_CIVISIBILITY_DEBUG_PORT")
  @Nullable
  public abstract Integer debugPort();

  /**
   * Returns the host of the signal server that the child JVMs report to.
   *
   * @return the host
   */
  @ConfigKey("DD_CIVISIBILITY_SIGNAL_SERVER_HOST")
  public abstract String signalServerHost();

  /**
   * Returns the port of the signal server that the child JVMs report to.
   *
   * @return the port, or zero for any free port
   */
  @ConfigKey("DD_CIVISIBILITY_SIGNAL_SERVER_PORT")
  public abstract int signalServerPort();

  /**
   * Returns the timeout of the requests to the signal server.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_CIVISIBILITY_SIGNAL_CLIENT_TIMEOUT_MILLIS")
  public abstract int signalClientTimeoutMillis();

  /**
   * Returns the version of the JaCoCo plugin that the build systems apply.
   *
   * @return the version
   */
  @Derived
  public String jacocoPluginVersion() {
    String version = configuredJacocoPluginVersion();
    return version != null ? version : DEFAULT_JACOCO_PLUGIN_VERSION;
  }

  /**
   * Tells whether the version of the JaCoCo plugin is set.
   *
   * @return whether the version is set
   */
  @Derived
  public boolean jacocoPluginVersionProvided() {
    return configuredJacocoPluginVersion() != null;
  }

  /**
   * Returns the agent JAR.
   *
   * @return the agent JAR file
   * @throws IllegalArgumentException if the agent JAR URI is unset or malformed
   */
  public File agentJarFile() {
    String uri = agentJarUri();
    if (uri == null || uri.isEmpty()) {
      throw new IllegalArgumentException("Agent JAR URI is not set in config");
    }
    try {
      return new File(new URI(uri));
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("Malformed agent JAR URI: " + uri, e);
    }
  }

  @Nullable
  static String noVersion() {
    return null;
  }
}
