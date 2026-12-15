package com.datadog.debugger.agent;

/**
 * Notified each time {@link ConfigurationUpdater} applies a new probe configuration.
 *
 * <p>Callbacks run on the thread applying the configuration, under the configuration lock, which
 * can be an application thread: implementations must be fast and must not create threads. An
 * exception thrown by a callback is logged and does not prevent the configuration from being
 * applied.
 */
public interface ProbeConfigurationListener {
  /**
   * Called before the new configuration is instrumented, so the listener can get ready before new
   * probes execute.
   *
   * @param previous the configuration applied so far, {@code null} for the first one
   * @param current the configuration about to be applied
   */
  void beforeApply(Configuration previous, Configuration current);

  /**
   * Called after the new configuration is instrumented, so removed probes no longer execute. Also
   * called if instrumenting the new configuration failed.
   *
   * @param previous the configuration applied so far, {@code null} for the first one
   * @param current the configuration just applied
   */
  void afterApply(Configuration previous, Configuration current);
}
