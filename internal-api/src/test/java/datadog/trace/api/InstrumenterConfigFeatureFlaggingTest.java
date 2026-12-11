package datadog.trace.api;

import static datadog.trace.api.config.FeatureFlaggingConfig.EXPERIMENTAL_FLAGGING_PROVIDER_ENABLED;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_CONFIGURATION_SOURCE;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_ENABLED;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.util.Properties;
import org.tabletest.junit.TableTest;

class InstrumenterConfigFeatureFlaggingTest {

  @TableTest({
    "scenario                    | enabled | source          | legacy  | resolvedEnabled | resolvedSource",
    "defaults                    |         |                 |         | true            | AGENTLESS     ",
    "blank source                |         | ' '             |         | true            | AGENTLESS     ",
    "remote config source        |         | 'remote_config' |         | true            | REMOTE_CONFIG ",
    "case insensitive source     |         | 'Remote_Config' | 'false' | true            | REMOTE_CONFIG ",
    "disabled wins over source   | 'false' | 'remote_config' |         | false           | REMOTE_CONFIG ",
    "disabled without source     | 'false' |                 |         | false           | AGENTLESS     ",
    "unsupported source          |         | 'offline'       | 'true'  | false           | INVALID       ",
    "padded source               |         | ' agentless '   |         | false           | INVALID       ",
    "unset is not a value        |         | 'unset'         |         | false           | INVALID       ",
    "invalid switch is skipped   | 'maybe' |                 |         | true            | AGENTLESS     ",
    "legacy enabled              |         |                 | 'true'  | true            | REMOTE_CONFIG ",
    "legacy enabled blank source |         | ' '             | 'true'  | true            | REMOTE_CONFIG ",
    "legacy disabled             |         |                 | 'false' | false           | UNSET         ",
    "source wins over legacy     |         | 'agentless'     | 'true'  | true            | AGENTLESS     ",
    "switch off wins over legacy | 'false' |                 | 'true'  | false           | AGENTLESS     ",
    "legacy off wins over switch | 'true'  |                 | 'false' | false           | UNSET         ",
    "invalid switch, legacy off  | 'maybe' |                 | 'false' | false           | UNSET         ",
    "invalid switch, legacy on   | 'maybe' |                 | 'true'  | true            | REMOTE_CONFIG "
  })
  void resolvesFeatureFlagging(
      final String enabled,
      final String source,
      final String legacy,
      final boolean resolvedEnabled,
      final FeatureFlaggingSource resolvedSource) {
    final Properties properties = new Properties();
    if (enabled != null) {
      properties.setProperty(FEATURE_FLAGS_ENABLED, enabled);
    }
    if (source != null) {
      properties.setProperty(FEATURE_FLAGS_CONFIGURATION_SOURCE, source);
    }
    if (legacy != null) {
      properties.setProperty(EXPERIMENTAL_FLAGGING_PROVIDER_ENABLED, legacy);
    }

    final InstrumenterConfig config =
        new InstrumenterConfig(
            ConfigProvider.withPropertiesOverride(properties),
            GlobalConfig.withPropertiesOverride(properties));

    assertEquals(resolvedEnabled, config.isFeatureFlaggingEnabled());
    assertEquals(resolvedSource, config.getFeatureFlaggingConfigurationSource());
  }
}
