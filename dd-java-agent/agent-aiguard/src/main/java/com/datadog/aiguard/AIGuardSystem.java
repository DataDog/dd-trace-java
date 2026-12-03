package com.datadog.aiguard;

import datadog.trace.api.Config;
import datadog.trace.api.aiguard.AIGuardConfig;
import de.thetaphi.forbiddenapis.SuppressForbidden;

public abstract class AIGuardSystem {

  private AIGuardSystem() {}

  /**
   * Starts AI Guard.
   *
   * @param config the AI Guard settings
   */
  public static void start(final AIGuardConfig config) {
    initializeSDK(config);
  }

  // TODO(CFG-17) Receive the intake and service identity settings as config groups instead of
  //  reading the legacy Config, once these groups exist.
  @SuppressForbidden
  private static void initializeSDK(final AIGuardConfig config) {
    final Config shared = Config.get();
    AIGuardInternal.install(
        config,
        shared.getApiKey(),
        shared.getApplicationKey(),
        shared.getServiceName(),
        shared.getEnv());
  }
}
