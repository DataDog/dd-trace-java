package com.datadog.profiling.otel.validation;

import com.datadog.profiling.otel.proto.dictionary.AttributeTable;
import com.datadog.profiling.otel.proto.dictionary.FunctionTable;
import com.datadog.profiling.otel.proto.dictionary.LinkTable;
import com.datadog.profiling.otel.proto.dictionary.LocationTable;
import com.datadog.profiling.otel.proto.dictionary.StackTable;
import com.datadog.profiling.otel.proto.dictionary.StringTable;

/**
 * Validator for OTLP profile structures to ensure compliance with OpenTelemetry specifications.
 * Validates dictionary table constraints, sample consistency, and reference integrity.
 */
public final class OtlpProfileValidator {

  private OtlpProfileValidator() {
    // Utility class
  }

  /**
   * Validates dictionary table constraints according to OTLP spec.
   *
   * @return validation result with any errors or warnings found
   */
  public static ValidationResult validateDictionaries(
      StringTable strings,
      FunctionTable functions,
      LocationTable locations,
      StackTable stacks,
      LinkTable links,
      AttributeTable attributes) {

    ValidationResult.Builder result = ValidationResult.builder();
    validateStringTable(strings, result);
    validateFunctionTable(functions, strings, result);
    validateLocationTable(locations, functions, result);
    validateStackTable(stacks, locations, result);
    validateLinkTable(links, result);
    validateAttributeTable(attributes, strings, result);
    return result.build();
  }

  private static void validateStringTable(StringTable strings, ValidationResult.Builder result) {
    // Check that table is not empty
    if (strings.size() == 0) {
      result.addError("StringTable is empty - must have at least index 0 (empty string)");
      return;
    }

    // Check that index 0 is empty string (null/unset sentinel)
    String index0 = strings.get(0);
    if (index0 == null) {
      result.addError("StringTable index 0 is null - should be empty string (\"\")");
    } else if (!index0.isEmpty()) {
      result.addError(
          "StringTable index 0 is not empty string - found: \""
              + index0
              + "\" (length "
              + index0.length()
              + ")");
    }

    // Check for duplicate strings (except index 0)
    for (int i = 1; i < strings.size(); i++) {
      String s = strings.get(i);
      for (int j = i + 1; j < strings.size(); j++) {
        if (s.equals(strings.get(j))) {
          result.addWarning(
              "StringTable has duplicate entries: index "
                  + i
                  + " and "
                  + j
                  + " both contain \""
                  + s
                  + "\"");
        }
      }
    }
  }

  private static void validateFunctionTable(
      FunctionTable functions, StringTable strings, ValidationResult.Builder result) {

    if (functions.size() == 0) {
      result.addError("FunctionTable is empty - must have at least index 0 (null/unset)");
      return;
    }

    // Validate that all function string indices reference valid strings
    for (int i = 0; i < functions.size(); i++) {
      FunctionTable.FunctionEntry entry = functions.get(i);
      String e = String.valueOf(i);
      checkIndex(
          result, "FunctionTable", e, "nameIndex", entry.nameIndex, "StringTable", strings.size());
      checkIndex(
          result,
          "FunctionTable",
          e,
          "systemNameIndex",
          entry.systemNameIndex,
          "StringTable",
          strings.size());
      checkIndex(
          result,
          "FunctionTable",
          e,
          "filenameIndex",
          entry.filenameIndex,
          "StringTable",
          strings.size());
    }
  }

  private static void validateLocationTable(
      LocationTable locations, FunctionTable functions, ValidationResult.Builder result) {

    if (locations.size() == 0) {
      result.addError("LocationTable is empty - must have at least index 0 (null/unset)");
      return;
    }

    // Validate that all location line entries reference valid functions
    for (int i = 0; i < locations.size(); i++) {
      LocationTable.LocationEntry entry = locations.get(i);
      if (entry.lines != null) {
        for (int lineIdx = 0; lineIdx < entry.lines.size(); lineIdx++) {
          checkIndex(
              result,
              "LocationTable",
              i + " line " + lineIdx,
              "functionIndex",
              entry.lines.get(lineIdx).functionIndex,
              "FunctionTable",
              functions.size());
        }
      }
    }
  }

  private static void validateStackTable(
      StackTable stacks, LocationTable locations, ValidationResult.Builder result) {

    if (stacks.size() == 0) {
      result.addError("StackTable is empty - must have at least index 0 (null/unset)");
      return;
    }

    // Check that index 0 is empty stack
    StackTable.StackEntry index0 = stacks.get(0);
    if (index0.locationIndices == null || index0.locationIndices.length != 0) {
      result.addError("StackTable index 0 must be empty stack (zero-length array)");
    }

    // Validate that all stack location indices reference valid locations
    for (int i = 0; i < stacks.size(); i++) {
      StackTable.StackEntry entry = stacks.get(i);
      if (entry.locationIndices != null) {
        for (int j = 0; j < entry.locationIndices.length; j++) {
          checkIndex(
              result,
              "StackTable",
              i + " location " + j,
              "index",
              entry.locationIndices[j],
              "LocationTable",
              locations.size());
        }
      }
    }
  }

  private static void validateLinkTable(LinkTable links, ValidationResult.Builder result) {
    if (links.size() == 0) {
      result.addError("LinkTable is empty - must have at least index 0 (null/unset)");
      return;
    }

    // Check that index 0 has zero trace/span IDs
    LinkTable.LinkEntry index0 = links.get(0);
    if (!isZeroBytes(index0.traceId) || !isZeroBytes(index0.spanId)) {
      result.addError(
          "LinkTable index 0 must have zero trace_id and span_id (null/unset sentinel)");
    }

    // Validate that all non-zero links have non-zero trace_id and span_id
    for (int i = 1; i < links.size(); i++) {
      LinkTable.LinkEntry entry = links.get(i);

      if (isZeroBytes(entry.traceId)) {
        result.addWarning("LinkTable entry " + i + " has zero trace_id (should be non-zero)");
      }

      if (isZeroBytes(entry.spanId)) {
        result.addWarning("LinkTable entry " + i + " has zero span_id (should be non-zero)");
      }
    }
  }

  private static void validateAttributeTable(
      AttributeTable attributes, StringTable strings, ValidationResult.Builder result) {

    if (attributes.size() == 0) {
      result.addError("AttributeTable is empty - must have at least index 0 (null/unset)");
      return;
    }

    // Validate that all attribute key and unit indices reference valid strings
    for (int i = 0; i < attributes.size(); i++) {
      AttributeTable.AttributeEntry entry = attributes.get(i);
      String e = String.valueOf(i);
      checkIndex(
          result, "AttributeTable", e, "keyIndex", entry.keyIndex, "StringTable", strings.size());
      checkIndex(
          result, "AttributeTable", e, "unitIndex", entry.unitIndex, "StringTable", strings.size());
    }
  }

  /** Reports an error when {@code index} is outside {@code [0, targetSize)}. */
  private static void checkIndex(
      ValidationResult.Builder result,
      String table,
      String entry,
      String field,
      int index,
      String targetTable,
      int targetSize) {
    if (index < 0 || index >= targetSize) {
      result.addError(
          table
              + " entry "
              + entry
              + " has invalid "
              + field
              + " "
              + index
              + " ("
              + targetTable
              + " size: "
              + targetSize
              + ")");
    }
  }

  private static boolean isZeroBytes(byte[] bytes) {
    if (bytes == null) {
      return true;
    }
    for (byte b : bytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }
}
