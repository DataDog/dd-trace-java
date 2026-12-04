package datadog.trace.api.ddagent;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.net.URI;
import java.net.URISyntaxException;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The settings of the connection to the Datadog Agent: its URL, or its host and port, its unix
 * domain socket or named pipe, and the timeout. The URL wins over the host and port it sets, and a
 * {@code unix} URL ignores the host, port and socket settings.
 */
@ConfigGroup
public abstract class AgentConnectionConfig {
  /** The key of the Agent connection settings, to load them from a config. */
  public static final ConfigGroupKey<AgentConnectionConfig> AGENT_CONNECTION_CONFIG_DESC =
      AgentConnectionConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(AgentConnectionConfig.class);

  static final String DEFAULT_HOST = "localhost";
  static final int DEFAULT_PORT = 8126;
  private static final String UNIX_SCHEME = "unix";
  private static final String UNIX_PREFIX = "unix://";

  @ConfigKey("DD_TRACE_AGENT_URL")
  abstract String configuredUrl();

  @ConfigKey("DD_AGENT_HOST")
  @Nullable
  abstract String configuredHost();

  @ConfigKey("DD_TRACE_AGENT_PORT")
  abstract int configuredPort();

  @ConfigKey("DD_TRACE_AGENT_UNIX_DOMAIN_SOCKET")
  @Nullable
  abstract String configuredUnixDomainSocket();

  /**
   * Returns the named pipe of the Agent.
   *
   * @return the named pipe, or {@code null} if none is configured
   */
  @ConfigKey("DD_TRACE_PIPE_NAME")
  @Nullable
  public abstract String namedPipe();

  /**
   * Returns the timeout of the requests to the Agent.
   *
   * @return the timeout, in seconds
   */
  @ConfigKey("DD_TRACE_AGENT_TIMEOUT")
  public abstract int timeout();

  /**
   * Returns the configured URL, parsed. An invalid URL is logged and ignored.
   *
   * @return the parsed URL, or {@code null} if none is configured or it is invalid
   */
  @Derived
  @Nullable
  URI parsedUrl() {
    String url = configuredUrl();
    if (url.isEmpty()) {
      return null;
    }
    try {
      return new URI(url);
    } catch (URISyntaxException e) {
      log.warn("trace.agent.url not configured correctly: {}. Ignoring", e.getMessage());
      return null;
    }
  }

  /**
   * Returns the host of the Agent: the host of the URL, else the configured host, else {@code
   * localhost}, without the brackets of an IPv6 address.
   *
   * @return the host
   */
  @Derived
  public String host() {
    String host = hostSetting();
    if (host == null || host.isEmpty()) {
      return DEFAULT_HOST;
    }
    return host.charAt(0) == '[' ? host.substring(1, host.length() - 1) : host;
  }

  /**
   * Returns the port of the Agent: the port of the URL, else the configured port, else {@code
   * 8126}.
   *
   * @return the port
   */
  @Derived
  public int port() {
    int port = portSetting();
    return port < 0 ? DEFAULT_PORT : port;
  }

  /**
   * Returns the URL of the Agent: the configured URL when it sets the host and port or is a {@code
   * unix} URL, else the URL built from the {@linkplain #host() host} and {@linkplain #port() port}.
   *
   * @return the URL
   */
  @Derived
  public String url() {
    URI url = parsedUrl();
    if (url != null && (urlSocket() != null || (url.getHost() != null && url.getPort() >= 0))) {
      return configuredUrl();
    }
    String host = host();
    return host.indexOf(':') != -1
        ? "http://[" + host + "]:" + port()
        : "http://" + host + ":" + port();
  }

  /**
   * Returns the unix domain socket of the Agent: the path of a {@code unix} URL, else the
   * configured socket, which may be given as a {@code unix://} URL.
   *
   * @return the socket path, or {@code null} if none is configured
   */
  @Derived
  @Nullable
  public String unixDomainSocket() {
    String socket = urlSocket();
    if (socket != null) {
      return socket;
    }
    socket = configuredUnixDomainSocket();
    return socket != null && socket.startsWith(UNIX_PREFIX)
        ? socket.substring(UNIX_PREFIX.length())
        : socket;
  }

  /**
   * Tells whether no setting locates the Agent: no host, port, socket or named pipe.
   *
   * @return {@code true} if the Agent is reached at its default location
   */
  @Derived
  public boolean configuredUsingDefault() {
    return hostSetting() == null
        && portSetting() < 0
        && unixDomainSocket() == null
        && namedPipe() == null;
  }

  /** Returns the socket path of a {@code unix} URL, else {@code null}. */
  @Nullable
  private String urlSocket() {
    URI url = parsedUrl();
    return url != null && UNIX_SCHEME.equals(url.getScheme()) ? url.getPath() : null;
  }

  /** Returns the host of the URL, else the configured host unless the URL is a socket one. */
  @Nullable
  private String hostSetting() {
    URI url = parsedUrl();
    String host = url != null ? url.getHost() : null;
    return host == null && urlSocket() == null ? configuredHost() : host;
  }

  /** Returns the port of the URL, else the configured port unless the URL is a socket one. */
  private int portSetting() {
    URI url = parsedUrl();
    int port = url != null ? url.getPort() : -1;
    return port < 0 && urlSocket() == null ? configuredPort() : port;
  }
}
