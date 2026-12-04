package datadog.trace.api.intake;

import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The settings of the Datadog intakes the agentless products send to: the site, and the API and
 * application keys. The default sources never read these keys from system properties.
 */
@ConfigGroup
public abstract class IntakeConfig {
  /** The key of the intake settings, to load them from a config. */
  public static final ConfigGroupKey<IntakeConfig> INTAKE_CONFIG_DESC =
      IntakeConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(IntakeConfig.class);

  /**
   * Returns the Datadog site, such as {@code datadoghq.com}.
   *
   * @return the site
   */
  @ConfigKey("DD_SITE")
  public abstract String site();

  @ConfigKey("DD_API_KEY")
  @Nullable
  abstract String configuredApiKey();

  @ConfigKey("DD_API_KEY_FILE")
  @Nullable
  abstract String apiKeyFile();

  @ConfigKey("DD_APPLICATION_KEY")
  @Nullable
  abstract String configuredApplicationKey();

  @ConfigKey("DD_APPLICATION_KEY_FILE")
  @Nullable
  abstract String applicationKeyFile();

  /**
   * Returns the API key: the trimmed content of the API key file, else the configured one when the
   * file is not set or cannot be read.
   *
   * @return the API key, or {@code null} if none is configured
   */
  @Derived
  @Nullable
  public String apiKey() {
    String file = apiKeyFile();
    if (file != null) {
      try {
        return readKey(file);
      } catch (IOException e) {
        log.error("Cannot read API key from file {}, skipping. Exception {}", file, e.getMessage());
      }
    }
    return configuredApiKey();
  }

  /**
   * Returns the application key: the trimmed content of the application key file, else the
   * configured one when the file is not set or cannot be read.
   *
   * @return the application key, or {@code null} if none is configured
   */
  @Derived
  @Nullable
  public String applicationKey() {
    String file = applicationKeyFile();
    if (file != null) {
      try {
        return readKey(file);
      } catch (IOException e) {
        log.error("Cannot read API key from file {}, skipping", file, e);
      }
    }
    return configuredApplicationKey();
  }

  private static String readKey(String file) throws IOException {
    return new String(Files.readAllBytes(Paths.get(file)), UTF_8).trim();
  }
}
