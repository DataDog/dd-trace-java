package datadog.config.test;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import java.lang.annotation.Inherited;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Sets the raw value of a key in the {@link datadog.config.Config} parameters that {@link
 * ConfigExtension} resolves. A value set on a method replaces the one set on its class.
 */
@Inherited
@Repeatable(SetConfig.List.class)
@Retention(RUNTIME)
@Target({TYPE, METHOD})
public @interface SetConfig {
  /**
   * Returns the declaration name of the key.
   *
   * @return the name, such as {@code DD_SITE}
   */
  String name();

  /**
   * Returns the raw value of the key.
   *
   * @return the raw value
   */
  String value();

  /** Holds the repeated {@link SetConfig} annotations of a class or method. */
  @Inherited
  @Retention(RUNTIME)
  @Target({TYPE, METHOD})
  @interface List {
    /**
     * Returns the repeated annotations.
     *
     * @return the annotations, in declaration order
     */
    SetConfig[] value();
  }
}
