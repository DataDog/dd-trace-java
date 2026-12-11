package datadog.trace.bootstrap;

import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectEnvConfig;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

/**
 * In AWS Lambda, Remote Configuration is off by default. Explicitly enabled AppSec still starts.
 * The Datadog Lambda wrapper sets the legacy {@code DD_REMOTE_CONFIG_ENABLED} to false.
 *
 * <p>Forked because the feature defaults are read once, when {@link Agent} is initialized, so the
 * Lambda environment must be set before that happens in this JVM.
 */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = "AWS_LAMBDA_FUNCTION_NAME", value = "my-function", env = true, addPrefix = false)
class AgentRemoteConfigLambdaForkedTest {
  @TempDir
  Path tempDir;

  @TableTest({
    "scenario                 | enabled | legacyEnabled | expected",
    "default                  |         |               | false   ",
    "enabled                  | 'true'  |               | true    ",
    "enabled with legacy key  |         | 'true'        | true    ",
    "disabled with legacy key |         | 'false'       | false   ",
    "either key enables       | 'true'  | 'false'       | true    "
  })
  void remoteConfigIsOffByDefaultInAwsLambda(String enabled, String legacyEnabled, boolean expected) {
    if (enabled != null) {
      injectEnvConfig("DD_REMOTE_CONFIGURATION_ENABLED", enabled, false);
    }
    if (legacyEnabled != null) {
      injectEnvConfig("DD_REMOTE_CONFIG_ENABLED", legacyEnabled, false);
    }

    assertEquals(expected, Agent.isRemoteConfigEnabled());
  }

  @TableTest({
    "appSecSetting | enableRemoteConfig | shouldStart",
    "'true'        | false              | true       ",
    "'1'           | false              | true       ",
    "'inactive'    | false              | false      ",
    "'inactive'    | true               | true       ",
    "'false'       | true               | false      "
  })
  void appSecStartupHonorsConfigurationFile(
      String appSecSetting,
      boolean enableRemoteConfig,
      boolean shouldStart
  ) throws IOException {
    Path configFile = tempDir.resolve("agent.properties");
    Files.write(configFile, singletonList("dd.appsec.enabled=" + appSecSetting));
    injectEnvConfig("DD_TRACE_CONFIG", configFile.toString());
    if (enableRemoteConfig) {
      injectEnvConfig("DD_REMOTE_CONFIGURATION_ENABLED", "true");
    }

    assertEquals(shouldStart, Agent.shouldStartAppSec(Agent.isRemoteConfigEnabled()));
  }
}
