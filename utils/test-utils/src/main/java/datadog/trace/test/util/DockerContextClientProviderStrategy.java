package datadog.trace.test.util;

import datadog.environment.OperatingSystem;
import java.net.URI;
import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.dockerclient.TransportConfig;
import org.testcontainers.shaded.com.github.dockerjava.core.DefaultDockerClientConfig;
import org.testcontainers.utility.TestcontainersConfiguration;

/**
 * Lets Testcontainers try the local Unix socket from the active Docker context.
 *
 * <p>The bundled docker-java client resolves {@code DOCKER_CONTEXT} or the context saved by {@code
 * docker context use}. The default Testcontainers environment strategy requires an explicit Docker
 * host before it tries that configuration. This provider reuses docker-java's lookup in the test
 * JVM, so Gradle and other test launchers can follow the context without invoking the Docker CLI.
 * Explicit host settings keep precedence, including the Docker-in-Docker host set in CI.
 *
 * @see <a href="https://github.com/testcontainers/testcontainers-java/issues/5837">Docker context
 *     support in Testcontainers</a>
 */
public final class DockerContextClientProviderStrategy extends DockerClientProviderStrategy {
  private static final String DEFAULT_SOCKET = "/var/run/docker.sock";
  private static final URI DEFAULT_HOST = URI.create("unix://" + DEFAULT_SOCKET);

  private URI dockerHost;

  @Override
  protected boolean isApplicable() {
    TestcontainersConfiguration configuration = TestcontainersConfiguration.getInstance();
    if (configuration.getUserProperty("tc.host", null) != null
        || ("auto".equals(configuration.getEnvVarOrProperty("dockerconfig.source", "auto"))
            && configuration.getEnvVarOrUserProperty("docker.host", null) != null)) {
      return false;
    }

    return isApplicable(DefaultDockerClientConfig.createDefaultConfigBuilder());
  }

  boolean isApplicable(DefaultDockerClientConfig.Builder builder) {
    if (builder.isDockerHostSetExplicitly()) {
      return false;
    }

    URI host = builder.build().getDockerHost();
    if (!"unix".equals(host.getScheme()) || host.getPath() == null || DEFAULT_HOST.equals(host)) {
      return false;
    }

    dockerHost = host;
    return true;
  }

  @Override
  public TransportConfig getTransportConfig() {
    return TransportConfig.builder().dockerHost(dockerHost).build();
  }

  @Override
  public String getDescription() {
    return "Docker context Unix socket (" + dockerHost + ")";
  }

  @Override
  protected int getPriority() {
    // Testcontainers tries explicit configuration first, then orders automatic strategies.
    return 99;
  }

  @Override
  protected boolean isPersistable() {
    return false;
  }

  @Override
  public String getRemoteDockerUnixSocketPath() {
    // Ryuk mounts the socket inside the Docker VM on macOS.
    return OperatingSystem.isMacOs() ? DEFAULT_SOCKET : null;
  }
}
