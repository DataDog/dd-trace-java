package com.datadog.iast.model;

import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static java.util.Collections.singletonList;

import datadog.trace.api.iast.VulnerabilityMarks;
import java.util.Collection;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.params.converter.ArgumentConversionException;
import org.junit.jupiter.params.converter.ArgumentConverter;

/**
 * Converts a {@link VulnerabilityMarks} constant name, or a list of names, to the combined mark
 * value.
 */
public class MarksConverter implements ArgumentConverter {
  @Override
  public Object convert(Object source, ParameterContext context)
      throws ArgumentConversionException {
    Collection<?> names =
        source instanceof Collection ? (Collection<?>) source : singletonList(source);
    int marks = NOT_MARKED;
    for (Object name : names) {
      marks |= mark(name.toString().trim());
    }
    return marks;
  }

  private static int mark(String name) {
    try {
      return VulnerabilityMarks.class.getField(name).getInt(null);
    } catch (ReflectiveOperationException e) {
      throw new ArgumentConversionException("Unknown vulnerability mark " + name, e);
    }
  }
}
