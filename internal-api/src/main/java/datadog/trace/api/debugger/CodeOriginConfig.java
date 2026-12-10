package datadog.trace.api.debugger;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.environment.JavaVirtualMachine;

/**
 * The Code Origin for spans settings. The switch and the interface support decide which code origin
 * instrumentations are installed, so they are build-time.
 */
@ConfigGroup
public abstract class CodeOriginConfig {
  /** The key of the Code Origin settings, to load them from a config. */
  public static final ConfigGroupKey<CodeOriginConfig> CODE_ORIGIN_CONFIG_DESC =
      CodeOriginConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch, on by default from Java 21. Dynamic Instrumentation also starts
   * Code Origin unless the key is explicitly disabled, and Remote Configuration can start and stop
   * it.
   *
   * @return whether Code Origin for spans is enabled at startup
   */
  // TODO(CFG-3) Declare no default in the registry: Code Origin is on by default from Java 21.
  @ConfigKey(
      value = "DD_CODE_ORIGIN_FOR_SPANS_ENABLED",
      lifecycle = BUILD_TIME,
      defaultMethod = "defaultEnabled")
  public abstract boolean enabled();

  /**
   * Tells whether the code origin of the spans is also recorded for the methods declared by
   * interfaces.
   *
   * @return whether the interfaces are supported
   */
  @ConfigKey(value = "DD_CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT", lifecycle = BUILD_TIME)
  public abstract boolean interfaceSupport();

  /**
   * Returns the largest number of user frames recorded for a span.
   *
   * @return the number of frames
   */
  @ConfigKey("DD_CODE_ORIGIN_MAX_USER_FRAMES")
  public abstract int maxUserFrames();

  static boolean defaultEnabled() {
    return JavaVirtualMachine.isJavaVersionAtLeast(21);
  }
}
