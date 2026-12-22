package com.datadog.profiling.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.datadog.profiling.otel.proto.dictionary.FunctionTable;
import com.datadog.profiling.otel.proto.dictionary.LocationTable;
import com.datadog.profiling.otel.proto.dictionary.StringTable;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/**
 * Verifies deduplication in the converter's dictionary tables (String, Function, Location),
 * accessed via reflection.
 */
class JfrToOtlpConverterDeduplicationTest {

  @Test
  void verifyDictionaryTableDeduplication() throws Exception {
    JfrToOtlpConverter converter = new JfrToOtlpConverter();

    // Access internal dictionary tables via reflection
    StringTable strings = getDictionaryTable(converter, "stringTable", StringTable.class);
    FunctionTable functions = getDictionaryTable(converter, "functionTable", FunctionTable.class);
    LocationTable locations = getDictionaryTable(converter, "locationTable", LocationTable.class);

    // Verify string deduplication
    int str1 = strings.intern("test.Class");
    int str2 = strings.intern("test.Class"); // Duplicate
    int str3 = strings.intern("other.Class"); // Different

    assertEquals(str1, str2, "Duplicate strings should return same index");
    assertNotEquals(str1, str3, "Different strings should return different index");

    // Initial size: 1 (index 0 for null/empty) + 2 unique strings = 3
    assertEquals(3, strings.size(), "StringTable should have 3 entries");

    // Verify function deduplication
    int method1 = strings.intern("method");
    int func1 = functions.intern(str1, method1, 0, 100);
    int func2 = functions.intern(str1, method1, 0, 100); // Duplicate
    int func3 = functions.intern(str3, method1, 0, 200); // Different class

    assertEquals(func1, func2, "Duplicate functions should return same index");
    assertNotEquals(func1, func3, "Different functions should return different index");

    // Function table size: 1 (index 0) + 2 unique functions = 3
    assertEquals(3, functions.size(), "FunctionTable should have 3 entries");

    // Verify location deduplication
    int loc1 = locations.intern(0, 0x1000, func1, 10, 0);
    int loc2 = locations.intern(0, 0x1000, func1, 10, 0); // Duplicate
    int loc3 = locations.intern(0, 0x2000, func1, 20, 0); // Different address

    assertEquals(loc1, loc2, "Duplicate locations should return same index");
    assertNotEquals(loc1, loc3, "Different locations should return different index");

    // Location table size: 1 (index 0) + 2 unique locations = 3
    assertEquals(3, locations.size(), "LocationTable should have 3 entries");
  }

  // Helper method to access private dictionary table fields using reflection
  @SuppressWarnings("unchecked")
  private <T> T getDictionaryTable(JfrToOtlpConverter converter, String fieldName, Class<T> type)
      throws Exception {
    Field field = JfrToOtlpConverter.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (T) field.get(converter);
  }
}
