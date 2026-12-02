package datadog.config.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class MapFormatTest {
  @TableTest({
    "scenario          | format            | value            | entries                          ",
    "key value         | KEY_VALUE         | 'a:1, b:2'       | [a: '1', b: '2']                 ",
    "custom separator  | EQUALS            | 'a=1 b=2'        | [a: '1', b: '2']                 ",
    "ordered           | ORDERED           | 'a:1,b:2'        | [a: '1', b: '2']                 ",
    "optional mappings | OPTIONAL_MAPPINGS | 'X-Header,b:tag' | [x-header: tags.x-header, b: tag]",
    "blank             | KEY_VALUE         | ' '              | [:]                              "
  })
  void parsesEntries(MapFormat format, String value, Map<String, String> entries) {
    assertEquals(entries, format.parse(value));
  }

  @TableTest({
    "scenario          | format            | value  ",
    "key value         | KEY_VALUE         | 'a:b,c'",
    "ordered           | ORDERED           | 'a:b,c'",
    "optional mappings | OPTIONAL_MAPPINGS | ':tag' "
  })
  void rejectsInvalidValues(MapFormat format, String value) {
    assertThrows(IllegalArgumentException.class, () -> format.parse(value));
  }

  @Test
  void mergesOrderedMapsInEntryOrder() {
    Map<String, String> merged = MapFormat.ORDERED.newMergedMap();

    assertInstanceOf(LinkedHashMap.class, merged);
    assertTrue(merged.isEmpty());
  }

  @TableTest({
    "scenario          | format           ",
    "key value         | KEY_VALUE        ",
    "optional mappings | OPTIONAL_MAPPINGS"
  })
  void mergesUnorderedMapsInHashMaps(MapFormat format) {
    Map<String, String> merged = format.newMergedMap();

    assertEquals(HashMap.class, merged.getClass());
    assertTrue(merged.isEmpty());
  }

  @TypeConverter
  public static MapFormat toMapFormat(String name) {
    switch (name) {
      case "KEY_VALUE":
        return MapFormat.KEY_VALUE;
      case "EQUALS":
        return MapFormat.keyValue('=');
      case "ORDERED":
        return MapFormat.ORDERED;
      case "OPTIONAL_MAPPINGS":
        return MapFormat.optionalMappings("tags", true);
      default:
        throw new IllegalArgumentException("Unknown map format " + name);
    }
  }
}
