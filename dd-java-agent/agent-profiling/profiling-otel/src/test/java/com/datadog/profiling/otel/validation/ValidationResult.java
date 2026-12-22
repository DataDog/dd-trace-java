package com.datadog.profiling.otel.validation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Result of OTLP profile validation containing errors and warnings. */
public final class ValidationResult {
  private final List<String> errors;
  private final List<String> warnings;

  private ValidationResult(List<String> errors, List<String> warnings) {
    this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
    this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
  }

  public static Builder builder() {
    return new Builder();
  }

  public boolean isValid() {
    return errors.isEmpty();
  }

  public List<String> getErrors() {
    return errors;
  }

  public List<String> getWarnings() {
    return warnings;
  }

  public String getReport() {
    StringBuilder sb = new StringBuilder();
    if (isValid()) {
      sb.append("Validation PASSED");
      if (!warnings.isEmpty()) {
        sb.append(" (").append(warnings.size()).append(" warnings)");
      }
    } else {
      sb.append("Validation FAILED (").append(errors.size()).append(" errors");
      if (!warnings.isEmpty()) {
        sb.append(", ").append(warnings.size()).append(" warnings");
      }
      sb.append(")");
    }

    if (!errors.isEmpty()) {
      sb.append("\n\nErrors:");
      for (String error : errors) {
        sb.append("\n  - ").append(error);
      }
    }

    if (!warnings.isEmpty()) {
      sb.append("\n\nWarnings:");
      for (String warning : warnings) {
        sb.append("\n  - ").append(warning);
      }
    }

    return sb.toString();
  }

  @Override
  public String toString() {
    return getReport();
  }

  /** Builder for creating validation results. */
  public static final class Builder {
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    private Builder() {}

    public Builder addError(String message) {
      errors.add(message);
      return this;
    }

    public Builder addWarning(String message) {
      warnings.add(message);
      return this;
    }

    public ValidationResult build() {
      return new ValidationResult(errors, warnings);
    }
  }
}
