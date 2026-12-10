package datadog.trace.api.debugger;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;

/**
 * The Exception Replay settings: the product switch, the rate and frame limits of the captures, and
 * the spans whose exceptions are captured.
 */
@ConfigGroup
public abstract class ExceptionReplayConfig {
  /** The key of the Exception Replay settings, to load them from a config. */
  public static final ConfigGroupKey<ExceptionReplayConfig> EXCEPTION_REPLAY_CONFIG_DESC =
      ExceptionReplayConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch. {@code DD_EXCEPTION_REPLAY_ENABLED} is an alias of the key, and
   * Remote Configuration can also start and stop the product.
   *
   * @return whether Exception Replay is enabled at startup
   */
  @ConfigKey("DD_EXCEPTION_DEBUGGING_ENABLED")
  public abstract boolean enabled();

  /**
   * Returns the largest number of exceptions analyzed per second.
   *
   * @return the number of exceptions
   */
  @ConfigKey("DD_EXCEPTION_REPLAY_MAX_EXCEPTION_ANALYSIS_LIMIT")
  public abstract int maxExceptionPerSecond();

  /**
   * Tells whether only the exceptions of the local root spans are captured.
   *
   * @return whether only the local root spans are captured
   */
  @ConfigKey("DD_INTERNAL_EXCEPTION_REPLAY_ONLY_LOCAL_ROOT")
  public abstract boolean onlyLocalRoot();

  /**
   * Returns the largest number of stack frames captured for an exception. {@code
   * DD_EXCEPTION_REPLAY_CAPTURE_MAX_FRAMES} is an alias of the key.
   *
   * @return the number of frames
   */
  @ConfigKey("DD_EXCEPTION_REPLAY_MAX_FRAMES_TO_CAPTURE")
  public abstract int maxCapturedFrames();

  /**
   * Returns the interval between two captures of the same exception.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_EXCEPTION_REPLAY_CAPTURE_INTERVAL_SECONDS")
  public abstract int captureInterval();

  /**
   * Tells whether the exceptions of the spans other than the local root spans are captured.
   *
   * @return whether the intermediate spans are captured
   */
  @ConfigKey("DD_EXCEPTION_REPLAY_CAPTURE_INTERMEDIATE_SPANS_ENABLED")
  public abstract boolean captureIntermediateSpansEnabled();
}
