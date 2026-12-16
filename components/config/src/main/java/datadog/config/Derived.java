package datadog.config;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Marks a method of a {@link ConfigGroup} whose value is computed once from the accessors and
 * families of the group, instead of on each call. The method must be non-private, non-final and
 * non-static, take no parameter and return an immutable value, non-null unless annotated {@code
 * Nullable}.
 *
 * <p>A runtime group computes its derived values when it is created, so derived values that need
 * each other overflow the stack there. A build-time group computes them on first access, so a
 * derived value that reads a runtime key only fails when it is read. A computation that throws is
 * not memoized: the next access computes again.
 */
@Retention(CLASS)
@Target(METHOD)
public @interface Derived {}
