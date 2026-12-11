package datadog.config;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Binds a key to an abstract accessor of a {@link ConfigGroup}. The declaration file gives the
 * aliases, default, type and sensitivity of the key; the return type of the accessor picks its
 * conversion.
 *
 * <pre>
 * &#64;ConfigKey(value = "DD_EXAMPLE_MODE", lifecycle = BUILD_TIME, parser = ModeParser.class)
 * abstract Mode mode();
 * </pre>
 */
@Retention(CLASS)
@Target(METHOD)
public @interface ConfigKey {
  /**
   * Returns the declaration name of the key.
   *
   * @return the name, in environment variable form
   */
  String value();

  /**
   * Returns the lifecycle of this binding. An annotation attribute cannot be {@code null}, so the
   * lifecycle of the group is the empty array, the default; one lifecycle, written {@code lifecycle
   * = BUILD_TIME}, overrides it. More than one is a compile error.
   *
   * @return no lifecycle for the lifecycle of the group, else the lifecycle of the binding
   */
  Lifecycle[] lifecycle() default {};

  /**
   * Returns how the value of the key is picked from the sources.
   *
   * @return the resolution mode
   */
  Resolution resolution() default Resolution.FIRST;

  /**
   * Returns the parser of the raw values, for return types the built-in conversions do not cover.
   * The parser needs a public constructor without parameter.
   *
   * @return the parser class, or {@link ValueParser} itself, the default, for the built-in
   *     conversion of the return type
   */
  @SuppressWarnings("rawtypes")
  Class<? extends ValueParser> parser() default ValueParser.class;

  /**
   * Returns the name of a non-private static method of the group, without parameter and returning
   * the type of the accessor, whose result is the default of the key instead of the declared one.
   * It suits defaults that depend on facts such as the platform or the JVM version. The method must
   * not read other settings, since groups do not depend on each other.
   *
   * @return the method name, or the empty string, the default, for the declared default
   */
  String defaultMethod() default "";
}
