package datadog.trace.bootstrap.config.provider;

import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.config.ConfigOrigin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.annotation.Nullable;

/** Writes the configuration files that sources read. */
final class ConfigTestFiles {
  private ConfigTestFiles() {}

  /**
   * Writes a stable configuration file and creates its source.
   *
   * @param directory the directory of the file
   * @param origin the origin of the source, which also names the file
   * @param configId the config id of the file, or {@code null} for none
   * @param values the default configuration of the file, keyed by environment variable name
   * @return the source over the file
   * @throws IOException if the file cannot be written
   */
  static StableConfigSource stableConfig(
      Path directory, ConfigOrigin origin, @Nullable String configId, Map<String, String> values)
      throws IOException {
    StringBuilder yaml = new StringBuilder();
    if (configId != null) {
      yaml.append("config_id: \"").append(configId).append("\"\n");
    }
    if (!values.isEmpty()) {
      yaml.append("apm_configuration_default:\n");
      values.forEach((name, value) ->
          yaml.append("  ").append(name).append(": \"").append(value).append("\"\n"));
    }
    Path file = directory.resolve(origin.value + ".yaml");
    Files.write(file, yaml.toString().getBytes(UTF_8));
    return new StableConfigSource(file.toString(), origin);
  }

  /**
   * Creates the source of a stable configuration file that does not exist.
   *
   * @param directory the directory where the file would be
   * @param origin the origin of the source
   * @return the source, which provides nothing
   */
  static StableConfigSource missingStableConfig(Path directory, ConfigOrigin origin) {
    return new StableConfigSource(directory.resolve("missing.yaml").toString(), origin);
  }

  /**
   * Writes a properties file.
   *
   * @param file the file to write
   * @param lines the lines of the file
   * @return the written file
   * @throws IOException if the file cannot be written
   */
  static Path propertiesFile(Path file, String... lines) throws IOException {
    Files.write(file, String.join("\n", lines).getBytes(UTF_8));
    return file;
  }
}
