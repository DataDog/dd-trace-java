package datadog.trace.api;

import static datadog.config.internal.ConfigInternals.freeze;
import static datadog.trace.api.Platform.isNativeImage;
import static datadog.trace.api.Platform.isNativeImageBuilder;
import static java.util.Objects.requireNonNull;

import datadog.config.Config;
import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigGroupKey;
import datadog.config.FrozenConfig;
import datadog.config.source.ConfigSource;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.config.provider.DefaultConfigSources;
import datadog.trace.bootstrap.config.provider.Slf4jConfigDiagnostics;
import java.util.List;
import java.util.Properties;
import javax.annotation.Nullable;
import org.slf4j.LoggerFactory;

/**
 * Holds the process-wide {@link Config} while the products migrate to config groups.
 *
 * <p>It is temporary, and only for the agent startup code, which loads groups from it and passes
 * them to the products, and for the code that cannot receive its groups as parameters: the legacy
 * {@link datadog.trace.api.Config} and {@link InstrumenterConfig}, advice, and decorators built as
 * static singletons. They {@linkplain #load load} the groups they need once from it, never on each
 * call. Other code receives its groups from startup code, and must not load them from it. It holds
 * the config only, never group instances.
 *
 * <p>The agent {@linkplain #installDefault() installs} the config at startup, and again at native
 * image runtime. Until then, {@link #load} builds a runtime config from the default sources.
 */
public final class GlobalConfig {
  // TODO(CFG-12) Restrict the callers of load to the agent startup code, the legacy config, advice
  //  and static decorators, with the @Restricted contract and a forbidden-apis signature elsewhere.
  private static final Object LOCK = new Object();
  @Nullable private static volatile Config config;

  private GlobalConfig() {}

  /**
   * Loads a group from the process-wide config, which keeps it. Before any install, the config is a
   * runtime one built from the default sources when first read.
   *
   * @param key the key of the group, such as {@code EXAMPLE_CONFIG_DESC}
   * @param <G> the type of the group
   * @return the group of the process-wide config
   */
  public static <G> G load(ConfigGroupKey<G> key) {
    return current().load(key);
  }

  /**
   * Returns the process-wide config, for the legacy {@link datadog.trace.api.Config} to load its
   * groups from. Before any install, it is a runtime config built from the default sources when
   * first read.
   *
   * @return the process-wide config
   */
  static Config current() {
    Config config = GlobalConfig.config;
    return config != null ? config : installLazily();
  }

  /**
   * Replaces the process-wide config.
   *
   * @param config the new process-wide config
   */
  public static void install(Config config) {
    requireNonNull(config, "config");
    synchronized (LOCK) {
      GlobalConfig.config = config;
    }
  }

  /**
   * Installs a config built from a new snapshot of the default sources: a build-time one in the
   * native image builder, whose build-time values the image keeps; at native image runtime, a
   * runtime one with these values; otherwise a runtime one. The agent calls it at startup and at
   * native image runtime, and test helpers after they change the configuration.
   */
  public static void installDefault() {
    install(createDefault(isNativeImageBuilder(), isNativeImage()));
  }

  /**
   * Installs a config built from a new snapshot of the default sources, as {@link
   * #installDefault()} does, but logs a failure instead of throwing it, so that a configuration
   * problem does not stop the agent.
   */
  public static void tryInstallDefault() {
    try {
      installDefault();
    } catch (Throwable e) {
      LoggerFactory.getLogger(GlobalConfig.class).warn("Failed to install the configuration", e);
    }
  }

  private static Config installLazily() {
    synchronized (LOCK) {
      Config config = GlobalConfig.config;
      if (config == null) {
        ConfigDiagnostics diagnostics = new Slf4jConfigDiagnostics();
        config =
            createRuntime(
                DefaultConfigSources.create(diagnostics),
                diagnostics,
                !isNativeImageBuilder(),
                null);
        GlobalConfig.config = config;
      }
      return config;
    }
  }

  /**
   * Creates the config the agent installs.
   *
   * @param imageBuilder whether the process is the native image builder
   * @param imageRuntime whether the process is a native image
   * @return the config
   */
  @VisibleForTesting
  static Config createDefault(boolean imageBuilder, boolean imageRuntime) {
    ConfigDiagnostics diagnostics = new Slf4jConfigDiagnostics();
    if (imageBuilder) {
      Config config =
          Config.builder()
              .sources(DefaultConfigSources.create(diagnostics))
              .diagnostics(diagnostics)
              .buildTime()
              .build();
      FrozenBuildTimeValues.values = freeze(config);
      return config;
    }
    // TODO(CFG-13) Read the stable configuration files again at native image runtime. The image
    //  keeps the ones read on the build machine, as the legacy configuration does, because their
    //  YAML parser cannot be part of the image.
    return createRuntime(
        DefaultConfigSources.create(diagnostics),
        diagnostics,
        true,
        imageRuntime ? FrozenBuildTimeValues.values : null);
  }

  /**
   * Creates a runtime config where properties override the default sources, in the order of {@link
   * datadog.trace.bootstrap.config.provider.ConfigProvider#withPropertiesOverride(Properties)}. It
   * reports to telemetry and logs problems as the default config does, and is not installed.
   *
   * @param properties the overriding properties, keyed by property name such as {@code service}
   * @return the config
   */
  static Config withPropertiesOverride(Properties properties) {
    ConfigDiagnostics diagnostics = new Slf4jConfigDiagnostics();
    return createRuntime(
        DefaultConfigSources.withPropertiesOverride(properties, diagnostics),
        diagnostics,
        !isNativeImageBuilder(),
        isNativeImage() ? FrozenBuildTimeValues.values : null);
  }

  private static Config createRuntime(
      List<ConfigSource> sources,
      ConfigDiagnostics diagnostics,
      boolean telemetry,
      @Nullable FrozenConfig frozen) {
    Config.Builder builder = Config.builder().sources(sources).diagnostics(diagnostics);
    if (telemetry) {
      builder.reporter(ConfigCollector.get());
    }
    if (frozen != null) {
      builder.frozenBuildTimeValues(frozen);
    }
    return builder.build();
  }

  /**
   * The build-time values of the native image: the native image builder initializes this class, so
   * the values are stored in the image heap. They hold no source.
   */
  static final class FrozenBuildTimeValues {
    @Nullable static volatile FrozenConfig values;

    private FrozenBuildTimeValues() {}
  }
}
