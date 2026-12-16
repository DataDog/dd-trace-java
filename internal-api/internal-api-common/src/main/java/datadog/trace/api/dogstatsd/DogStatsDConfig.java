package datadog.trace.api.dogstatsd;

import static datadog.trace.util.ConfigStrings.parseSetOfItems;
import static java.util.Collections.emptyList;
import static java.util.Collections.unmodifiableList;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The DogStatsD settings: the default port, the named pipe, the DogStatsD process the agent
 * launches, and the sizes of the StatsD client.
 */
@ConfigGroup
public abstract class DogStatsDConfig {
  /** The key of the DogStatsD settings, to load them from a config. */
  public static final ConfigGroupKey<DogStatsDConfig> DOG_STATS_D_CONFIG_DESC =
      DogStatsDConfigDescriptor.INSTANCE;

  /**
   * Returns the default port of DogStatsD, used until the Datadog Agent reports another one.
   *
   * @return the port
   */
  @ConfigKey("DD_DOGSTATSD_PORT")
  public abstract int port();

  /**
   * Returns the named pipe DogStatsD listens on.
   *
   * @return the pipe name, or {@code null} for none
   */
  @ConfigKey("DD_DOGSTATSD_PIPE_NAME")
  @Nullable
  public abstract String namedPipe();

  /**
   * Returns the path of the DogStatsD executable the agent launches in Azure App Services.
   *
   * @return the path, or {@code null} to not launch DogStatsD
   */
  @ConfigKey("DD_DOGSTATSD_PATH")
  @Nullable
  public abstract String path();

  // TODO(CFG-2) Bind the arguments as List<String> and drop the derived value once the
  //  configuration registry declares them as an array instead of a string.
  @ConfigKey("DD_DOGSTATSD_ARGS")
  @Nullable
  abstract String configuredArgs();

  /**
   * Returns the size of the queue of the StatsD client.
   *
   * @return the number of messages, or {@code null} for the client default
   */
  @ConfigKey("DD_STATSD_CLIENT_QUEUE_SIZE")
  @Nullable
  public abstract Integer clientQueueSize();

  /**
   * Returns the size of the socket buffer of the StatsD client, for Unix domain sockets.
   *
   * @return the size, in bytes, or {@code null} for the client default
   */
  @ConfigKey("DD_STATSD_CLIENT_SOCKET_BUFFER")
  @Nullable
  public abstract Integer clientSocketBuffer();

  /**
   * Returns the socket timeout of the StatsD client, for Unix domain sockets.
   *
   * @return the timeout, in milliseconds, or {@code null} for the client default
   */
  @ConfigKey("DD_STATSD_CLIENT_SOCKET_TIMEOUT")
  @Nullable
  public abstract Integer clientSocketTimeout();

  /**
   * Returns the arguments of the DogStatsD executable the agent launches. The value is split on
   * commas and whitespaces; duplicate arguments and arguments shorter than two characters are
   * dropped.
   *
   * @return the unmodifiable arguments, none if unset
   */
  @Derived
  public List<String> args() {
    String args = configuredArgs();
    return args == null
        ? emptyList()
        : unmodifiableList(new ArrayList<>(parseSetOfItems(args, true)));
  }
}
