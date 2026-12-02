package datadog.config;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Binds a key family to an abstract accessor of a {@link ConfigGroup} that returns a {@link
 * KeyFamily}. The members of the family are the declared keys that match its pattern and have its
 * type.
 *
 * <pre>
 * &#64;ConfigKeyFamily("DD_{name}_ENABLED")
 * public abstract KeyFamily&lt;Boolean&gt; integrationToggles();
 * </pre>
 */
@Retention(CLASS)
@Target(METHOD)
public @interface ConfigKeyFamily {
  /**
   * Returns the pattern of the names of the keys.
   *
   * @return the pattern, where {@code {name}} stands for the name a lookup gives, such as {@code
   *     DD_{name}_ENABLED}
   */
  String value();

  /**
   * Returns the lifecycle of the keys read through this family, as {@link ConfigKey#lifecycle()}
   * does for one key: empty, the default, for the lifecycle of the group.
   *
   * @return no lifecycle for the lifecycle of the group, else the lifecycle of the family
   */
  Lifecycle[] lifecycle() default {};
}
