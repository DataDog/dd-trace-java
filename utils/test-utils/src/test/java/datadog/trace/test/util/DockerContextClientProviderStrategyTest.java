package datadog.trace.test.util;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;
import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.shaded.com.github.dockerjava.core.DefaultDockerClientConfig;
import org.testcontainers.shaded.com.google.common.hash.Hashing;

class DockerContextClientProviderStrategyTest {
  @TempDir Path dockerConfig;
  private final DockerContextClientProviderStrategy strategy =
      new DockerContextClientProviderStrategy();

  @Test
  void resolvesTheSavedContext() throws IOException {
    selectContext("saved");
    writeContext("saved", "unix:///tmp/saved.sock");

    assertTrue(strategy.isApplicable(configBuilder()));
    assertEquals(
        URI.create("unix:///tmp/saved.sock"), strategy.getTransportConfig().getDockerHost());
  }

  @Test
  void explicitContextOverridesTheSavedContext() throws IOException {
    selectContext("saved");
    writeContext("saved", "unix:///tmp/saved.sock");
    writeContext("selected", "unix:///tmp/selected.sock");

    assertTrue(strategy.isApplicable(configBuilder().withDockerContext("selected")));
    assertEquals(
        URI.create("unix:///tmp/selected.sock"), strategy.getTransportConfig().getDockerHost());
  }

  @Test
  void defersToAnExplicitDockerHost() throws IOException {
    selectContext("saved");
    writeContext("saved", "unix:///tmp/saved.sock");

    assertFalse(strategy.isApplicable(configBuilder().withDockerHost("unix:///tmp/explicit.sock")));
  }

  @TableTest({
    "context | endpoint               ",
    "default |                        ",
    "missing |                        ",
    "remote  | tcp://example.test:2376",
    "remote  | ssh://example.test     "
  })
  void defersToBuiltInStrategies(String context, String endpoint) throws IOException {
    selectContext(context);
    if (endpoint != null && !endpoint.isEmpty()) {
      writeContext(context, endpoint);
    }

    assertFalse(strategy.isApplicable(configBuilder()));
  }

  @Test
  void testcontainersCanDiscoverTheStrategy() {
    ServiceLoader<DockerClientProviderStrategy> strategies =
        ServiceLoader.load(DockerClientProviderStrategy.class);

    assertTrue(
        StreamSupport.stream(strategies.spliterator(), false)
            .anyMatch(DockerContextClientProviderStrategy.class::isInstance));
  }

  private DefaultDockerClientConfig.Builder configBuilder() {
    return new DefaultDockerClientConfig.Builder().withDockerConfig(dockerConfig.toString());
  }

  private void selectContext(String name) throws IOException {
    Files.write(
        dockerConfig.resolve("config.json"),
        ("{\"currentContext\":\"" + name + "\"}").getBytes(UTF_8));
  }

  private void writeContext(String name, String host) throws IOException {
    String contextId = Hashing.sha256().hashString(name, UTF_8).toString();
    Path metadata = Files.createDirectories(dockerConfig.resolve("contexts/meta/" + contextId));
    String json =
        "{\"Name\":\"" + name + "\",\"Endpoints\":{\"docker\":{\"Host\":\"" + host + "\"}}}";
    Files.write(metadata.resolve("meta.json"), json.getBytes(UTF_8));
  }
}
