package datadog.trace.bootstrap;

import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.api.Config;
import datadog.trace.api.ProductActivation;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Outside AWS Lambda the bootstrap Remote Configuration check stays on by default.
 */
@ExtendWith(WithConfigExtension.class)
class AgentRemoteConfigTest {
  @Test
  void remoteConfigIsOnByDefaultOutsideAwsLambda() {
    assertTrue(Agent.isRemoteConfigEnabled());
  }

  @Test
  void inactiveAppSecSkipsStartupWhenConfigFileDisablesPolling(@TempDir Path tempDir)
      throws IOException {
    Path configFile = tempDir.resolve("agent.properties");
    Files.write(
        configFile,
        asList("dd.appsec.enabled=inactive", "dd.remote_configuration.enabled=false")
    );
    injectEnvConfig("DD_TRACE_CONFIG", configFile.toString());

    boolean bootstrapPollingEnabled = Agent.isRemoteConfigEnabled();
    assertTrue(bootstrapPollingEnabled);
    assertFalse(Config.get().isRemoteConfigEnabled());
    assertEquals(ProductActivation.ENABLED_INACTIVE, Config.get().getAppSecActivation());
    assertFalse(Agent.shouldStartAppSec(bootstrapPollingEnabled));
  }
}
