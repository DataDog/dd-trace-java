package datadog.trace.api.debugger;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;

/** The distributed debugger settings: the switch of the trigger probes. */
@ConfigGroup
public abstract class DistributedDebuggerConfig {
  /** The key of the distributed debugger settings, to load them from a config. */
  public static final ConfigGroupKey<DistributedDebuggerConfig> DISTRIBUTED_DEBUGGER_CONFIG_DESC =
      DistributedDebuggerConfigDescriptor.INSTANCE;

  /**
   * Returns the switch of the trigger probes. Remote Configuration can also start and stop the
   * distributed debugger.
   *
   * @return whether the distributed debugger is enabled at startup
   */
  @ConfigKey("DD_DISTRIBUTED_DEBUGGER_ENABLED")
  public abstract boolean enabled();
}
