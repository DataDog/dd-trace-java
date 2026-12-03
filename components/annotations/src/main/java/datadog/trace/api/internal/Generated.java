package datadog.trace.api.internal;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Marks generated code, so that coverage tools skip it. Its retention keeps it in the class files,
 * where such tools look for it.
 */
@Retention(CLASS)
@Target({TYPE, METHOD})
public @interface Generated {}
