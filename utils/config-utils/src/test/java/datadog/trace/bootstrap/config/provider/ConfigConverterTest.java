package datadog.trace.bootstrap.config.provider;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

public class ConfigConverterTest {

  @TableTest({
    "scenario     | stringValue | expectedConvertedValue",
    "true         | true        | true                  ",
    "TRUE         | TRUE        | true                  ",
    "True         | True        | true                  ",
    "1            | 1           | true                  ",
    "false        | false       | false                 ",
    "null         |             |                       ",
    "empty string | ''          |                       ",
    "blank string | '  '        |                       ",
    "0            | 0           | false                 "
  })
  void convertBooleanProperties(String stringValue, Boolean expectedConvertedValue) {
    assertEquals(expectedConvertedValue, ConfigConverter.valueOf(stringValue, Boolean.class));
  }

  @TableTest({
    "invalidValue",
    "42.42       ",
    "' true '    ",
    "yes         "
  })
  void convertBooleanPropertiesThrowsExceptionForInvalidValues(String invalidValue) {
    ConfigConverter.InvalidBooleanValueException exception =
        assertThrows(
            ConfigConverter.InvalidBooleanValueException.class,
            () -> ConfigConverter.valueOf(invalidValue, Boolean.class));
    assertTrue(exception.getMessage().contains("Invalid boolean value:"));
  }

  @Test
  void parsesLists() {
    assertEquals(asList("a", "b"), ConfigConverter.parseList(" a , b "));
    assertEquals(asList("a", "b"), ConfigConverter.parseList("a b", ' '));
  }

  @TableTest({
    "scenario         | mapString | separator | expected        ",
    "valid map        | 'a:1,b:2' | :         | [a: '1', b: '2']",
    "custom separator | 'a=1 b=2' | =         | [a: '1', b: '2']",
    "blank            | '  '      | :         | [:]             ",
    "invalid          | 'a:b,c,d' | :         | [:]             "
  })
  void parsesMapsAndReadsInvalidMapsAsEmpty(
      String mapString, char separator, Map<String, String> expected) {
    assertEquals(expected, ConfigConverter.parseMap(mapString, "test", separator));
  }

  @Test
  void readsInvalidMapsAsNewMutableMaps() {
    Map<String, String> map = ConfigConverter.parseMap("a:b,c,d", "test");
    map.put("key", "value");
    Map<String, String> ordered = ConfigConverter.parseOrderedMap("a:b,c,d", "test");
    ordered.put("key", "value");
    Map<String, String> mappings =
        ConfigConverter.parseMapWithOptionalMappings(":tag", "test", "", true);
    mappings.put("key", "value");

    assertEquals(HashMap.class, map.getClass());
    assertInstanceOf(LinkedHashMap.class, ordered);
    assertEquals(HashMap.class, mappings.getClass());
  }

  @Test
  void parsesOrderedMapsInEntryOrder() {
    Map<String, String> map = ConfigConverter.parseOrderedMap("c:3,a:1,b:2", "test");

    assertEquals(asList("c", "a", "b"), new ArrayList<>(map.keySet()));
  }

  @TableTest({
    "mapString                                | separator | expected                                           ",
    "key1:value1,key2:value2                  | :         | [key1: value1, key2: value2]                       ",
    "key1:value1 key2:value2                  | :         | [key1: value1, key2: value2]                       ",
    "env:test aKey:aVal bKey:bVal cKey:       | :         | [env: test, aKey: aVal, bKey: bVal, cKey: '']      ",
    "env:test,aKey:aVal,bKey:bVal,cKey:       | :         | [env: test, aKey: aVal, bKey: bVal, cKey: '']      ",
    "env:test,aKey:aVal bKey:bVal cKey:       | :         | [env: test, aKey: 'aVal bKey:bVal cKey:']          ",
    "env:test     bKey :bVal dKey: dVal cKey: | :         | [env: test, bKey: '', dKey: '', dVal: '', cKey: '']",
    "env :test, aKey : aVal bKey:bVal cKey:   | :         | [env: test, aKey: 'aVal bKey:bVal cKey:']          ",
    "env:keyWithA:Semicolon bKey:bVal cKey    | :         | [env: 'keyWithA:Semicolon', bKey: bVal, cKey: '']  ",
    "env:keyWith:  , ,   Lots:Of:Semicolons   | :         | [env: 'keyWith:', Lots: 'Of:Semicolons']           ",
    "a:b,c,d                                  | :         | [a: b, c: '', d: '']                               ",
    "a,1                                      | :         | [a: '', 1: '']                                     ",
    "a:b:c:d                                  | :         | [a: 'b:c:d']                                       ",
    "noDelimiters                             | :         | [noDelimiters: '']                                 ",
    "                                         | :         | [:]                                                ",
    "'            '                           | :         | [:]                                                ",
    ",,,,,,,,,,,,                             | :         | [:]                                                ",
    "', , , , , , '                           | :         | [:]                                                "
  })
  void parsingMapWithListOfArgSeparatorsForWithKeyValueSeparator(
      String mapString, char separator, Map<String, String> expected) {
    List<Character> separatorList = asList(',', ' ');
    assertEquals(expected, ConfigConverter.parseTraceTagsMap(mapString, separator, separatorList));
  }

  @TableTest({
    "scenario | mapString             | expected                             ",
    "mappings | 'header1,header2:two' | [header1: tags.header1, header2: two]",
    "invalid  | ':tag'                | [:]                                  "
  })
  void parsesMapsWithOptionalMappingsAndReadsInvalidOnesAsEmpty(
      String mapString, Map<String, String> expected) {
    assertEquals(
        expected, ConfigConverter.parseMapWithOptionalMappings(mapString, "test", "tags", true));
  }

  @Test
  void parsesIntegerRangeSets() {
    BitSet expected = new BitSet();
    expected.set(400, 403);

    assertEquals(expected, ConfigConverter.parseIntegerRangeSet("400-402", "test"));
    assertThrows(
        NumberFormatException.class, () -> ConfigConverter.parseIntegerRangeSet("400-", "test"));
  }
}
