package datadog.config.internal;

import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Marks generated config group code, so that coverage tools skip it. Its retention keeps it in the
 * class files, where such tools look for it.
 */
@Retention(CLASS)
@Target(TYPE)
public @interface Generated {}
