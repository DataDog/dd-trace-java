package datadog.config.sample;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.net.URI;
import javax.annotation.Nullable;

/**
 * A sample group whose derived values have two bugs that creation reveals: they call each other
 * endlessly when no key is set, and {@link #host()} is {@code null} for an agent URL without host.
 */
@ConfigGroup
public abstract class AgentConnectionConfig {
  public static final ConfigGroupKey<AgentConnectionConfig> AGENT_CONNECTION_CONFIG_DESC =
      AgentConnectionConfigDescriptor.INSTANCE;

  @ConfigKey("DD_TRACE_AGENT_URL")
  @Nullable
  abstract String configuredUrl();

  @ConfigKey("DD_AGENT_HOST")
  @Nullable
  abstract String configuredHost();

  @Derived
  public String url() {
    String url = configuredUrl();
    return url != null ? url : "http://" + host() + ":8126";
  }

  @Derived
  public String host() {
    String host = configuredHost();
    return host != null ? host : URI.create(url()).getHost();
  }
}
