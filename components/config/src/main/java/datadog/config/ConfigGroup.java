package datadog.config;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import javax.annotation.Nonnull;
import javax.annotation.meta.TypeQualifierDefault;

/**
 * Marks a config group: an abstract class that binds configuration keys to accessors, with {@link
 * ConfigKey} and {@link ConfigKeyFamily}, and computes values from them with {@link Derived}. The
 * config annotation processor generates its implementations and its descriptor.
 *
 * <p>A group declares its {@linkplain ConfigGroupKey key}, named after the group in upper snake
 * case with a {@code _DESC} suffix, which the processor requires:
 *
 * <pre>{@code
 * public static final ConfigGroupKey<ExampleConfig> EXAMPLE_CONFIG_DESC =
 *     ExampleConfigDescriptor.INSTANCE;
 * }</pre>
 *
 * <p>Code holding a {@link Config} loads the group with {@code config.load(EXAMPLE_CONFIG_DESC)}.
 *
 * <p>Every method of a group is non-null unless annotated {@code @Nullable}.
 */
@Nonnull
@TypeQualifierDefault(METHOD)
@Retention(CLASS)
@Target(TYPE)
public @interface ConfigGroup {
  /**
   * Returns the lifecycle of the keys and families of the group that do not declare their own.
   *
   * @return the lifecycle of the group
   */
  Lifecycle lifecycle() default Lifecycle.RUNTIME;
}
