package datadog.config;

/**
 * Identifies a config group type, so that the group can be loaded from a {@link Config} with {@link
 * Config#load}. Each group declares its key, which the config annotation processor generates:
 *
 * <pre>{@code
 * public static final ConfigGroupKey<ExampleConfig> EXAMPLE_CONFIG_DESC =
 *     ExampleConfigDescriptor.INSTANCE;
 * }</pre>
 *
 * @param <G> the type of the group
 */
public interface ConfigGroupKey<G> {}
