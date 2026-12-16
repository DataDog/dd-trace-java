package datadog.config.internal;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.Resolution;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class ValueParsingTest {
  @TableTest({
    "scenario | value | expected",
    "true     | true  | true    ",
    "TRUE     | TRUE  | true    ",
    "True     | True  | true    ",
    "1        | 1     | true    ",
    "false    | false | false   ",
    "FALSE    | FALSE | false   ",
    "0        | 0     | false   "
  })
  void parsesBooleans(String value, boolean expected) {
    assertEquals(expected, ValueParsing.parseBoolean(value));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "42.42",
        "tru",
        "truee",
        "true ",
        " true",
        " true ",
        "   true  ",
        "notABool",
        "yes",
        "no",
        "on",
        "off",
        ""
      })
  void rejectsInvalidBooleans(String invalidValue) {
    IllegalArgumentException exception =
        assertThrows(IllegalArgumentException.class, () -> ValueParsing.parseBoolean(invalidValue));
    assertEquals("Invalid boolean value: " + invalidValue, exception.getMessage());
  }

  @TableTest({
    "scenario              | value           | expected       ",
    "constant name         | FIRST           | FIRST          ",
    "lower case            | first_not_blank | FIRST_NOT_BLANK",
    "slash as underscore   | first/not/blank | FIRST_NOT_BLANK",
    "mixed case with slash | First/Not_Blank | FIRST_NOT_BLANK"
  })
  void parsesEnumConstants(String value, Resolution expected) {
    assertEquals(expected, ValueParsing.parseEnum(Resolution.class, value));
  }

  @TableTest({
    "scenario         | value    ",
    "unknown constant | LAST     ",
    "blank            | ' '      ",
    "spaces kept      | ' FIRST '"
  })
  void rejectsUnknownEnumConstants(String value) {
    assertThrows(
        IllegalArgumentException.class, () -> ValueParsing.parseEnum(Resolution.class, value));
  }

  @TableTest({
    "scenario           | value     | separator | expected  ",
    "null               |           | ','       | []        ",
    "empty              | ''        | ','       | []        ",
    "blank              | '  '      | ','       | []        ",
    "single item        | a         | ','       | [a]       ",
    "items trimmed      | ' a , b ' | ','       | [a, b]    ",
    "empty items kept   | 'a,,b'    | ','       | [a, '', b]",
    "trailing separator | 'a,'      | ','       | [a, '']   ",
    "leading separator  | ',a'      | ','       | ['', a]   ",
    "space separated    | 'a b'     | ' '       | [a, b]    ",
    "double space       | 'a  b'    | ' '       | [a, '', b]",
    "commas in items    | 'a,b c'   | ' '       | ['a,b', c]"
  })
  void parsesLists(String value, char separator, List<String> expected) {
    List<String> list = ValueParsing.parseList(value, separator);

    assertEquals(expected, list);
    assertThrows(UnsupportedOperationException.class, () -> list.add("x"));
  }

  @TableTest({
    "mapString                                     | separator | expected                                        ",
    "a:1, a:2, a:3                                 | :         | [a: '3']                                        ",
    "a:b,c:d,e:                                    | :         | [a: b, c: d]                                    ",
    "a:1  a:2  a:3                                 | :         | [a: '3']                                        ",
    "a:b c:d e:                                    | :         | [a: b, c: d]                                    ",
    "a:a;                                          | :         | [a: a;]                                         ",
    "'key 1!:va|ue_1,'                             | :         | [key 1!: 'va|ue_1']                             ",
    "'key 1!:va|ue_1 '                             | :         | [key 1!: 'va|ue_1']                             ",
    "' key1 :value1 ,\t key2:  value2'             | :         | [key1: value1, key2: value2]                    ",
    "a:b, b:c, c:d, d: e                           | :         | [a: b, b: c, c: d, d: e]                        ",
    "key1 :value1  \t key2:  value2                | :         | [key1: value1, key2: value2]                    ",
    "dyno:web.1 dynotype:web appname:******        | :         | [dyno: web.1, dynotype: web, appname: ******]   ",
    "is:val:id                                     | :         | [is: 'val:id']                                  ",
    "a:b,is:val:id,x:y                             | :         | [a: b, is: 'val:id', x: y]                      ",
    "a:b:c:d                                       | :         | [a: 'b:c:d']                                    ",
    "fooa:barb, foob:barc, fooc: bard, food: bare, | :         | [fooa: barb, foob: barc, fooc: bard, food: bare]",
    "a:b=c=d                                       | :         | [a: b=c=d]                                      ",
    "a:                                            | :         | [:]                                             ",
    "''                                            | :         | [:]                                             ",
    "1                                             | :         | [:]                                             ",
    "a                                             | :         | [:]                                             ",
    "a,1                                           | :         | [:]                                             ",
    "!a                                            | :         | [:]                                             ",
    "'    '                                        | :         | [:]                                             ",
    ",,,,                                          | :         | [:]                                             ",
    ":,:,:,:                                       | :         | [:]                                             ",
    "': : : : '                                    | :         | [:]                                             ",
    "::::                                          | :         | [:]                                             ",
    "a=b,c=d,e=                                    | =         | [a: b, c: d]                                    ",
    "a;b,c;d,e;                                    | ;         | [a: b, c: d]                                    ",
    "a=b=c=d                                       | =         | [a: b=c=d]                                      ",
    "a=b:c:d                                       | =         | [a: 'b:c:d']                                    ",
    "====                                          | =         | [:]                                             "
  })
  void parseMapProperly(String mapString, char separator, Map<String, String> expected) {
    assertEquals(expected, ValueParsing.parseMap(mapString, separator));
  }

  @TableTest({
    "scenario           | mapString                                 | reason                                       ",
    "key only after map | a:b,c,d                                   | Non white space characters after trailing ','",
    "comma in key       | a:b,c,d,k:v                               | Illegal ',' character in key 'c,d,k'         ",
    "space in value     | key1:val1 with_space:and_colon, key2:val2 | Illegal ' ' character in value for key 'key1'"
  })
  void rejectsInvalidMaps(String mapString, String reason) {
    IllegalArgumentException exception =
        assertThrows(IllegalArgumentException.class, () -> ValueParsing.parseMap(mapString, ':'));
    assertEquals(reason, exception.getMessage());
  }

  @Test
  void parsesOrderedMapsInEntryOrder() {
    Map<String, String> map = ValueParsing.parseOrderedMap("c:3, a:1 ,b:2");

    assertInstanceOf(LinkedHashMap.class, map);
    assertEquals(asList("c", "a", "b"), new ArrayList<>(map.keySet()));
    assertEquals(asList("3", "1", "2"), new ArrayList<>(map.values()));
  }

  @TableTest({
    "scenario | mapString | expected",
    "null     |           | [:]     ",
    "blank    | '  '      | [:]     "
  })
  void parsesUnsetOrderedMapsAsEmpty(String mapString, Map<String, String> expected) {
    assertEquals(expected, ValueParsing.parseOrderedMap(mapString));
  }

  @Test
  void rejectsInvalidOrderedMaps() {
    assertThrows(IllegalArgumentException.class, () -> ValueParsing.parseOrderedMap("a:b,c,d"));
  }

  @TableTest({
    "mapString                     | expected                              | lowercaseKeys | defaultPrefix           ",
    "header1:one,header2:two       | [header1: one, header2: two]          | false         | ''                      ",
    "header1:one, header2:two      | [header1: one, header2: two]          | false         | ''                      ",
    "header1,header2:two           | [header1: header1, header2: two]      | false         | ''                      ",
    "Header1:one,header2:two       | [header1: one, header2: two]          | true          | ''                      ",
    "'\"header1:one,header2:two\"' | ['\"header1': one, header2: 'two\"']  | true          | ''                      ",
    "header1                       | [header1: header1]                    | true          | ''                      ",
    ",header1:tag                  | [header1: tag]                        | true          | ''                      ",
    "header1:tag,                  | [header1: tag]                        | true          | ''                      ",
    "header:tag:value              | [header: 'tag:value']                 | true          | ''                      ",
    "header1 header2:two           | [header1: tags.header1, header2: two] | true          | tags.                   ",
    "header1                       | [header1: tags.header1]               | true          | tags                    ",
    "header1                       | [header1: header1]                    | true          |                         ",
    "''                            | [:]                                   | true          | ''                      ",
    "                              | [:]                                   | true          | ''                      ",
    "*                             | [*: 'datadog.response.headers.']      | true          | datadog.response.headers",
    "*:                            | [:]                                   | true          | datadog.response.headers",
    "*,header1:tag                 | [*: 'datadog.response.headers.']      | true          | datadog.response.headers",
    "header1:tag,*                 | [*: 'datadog.response.headers.']      | true          | datadog.response.headers"
  })
  void testParseMapWithOptionalMappings(
      String mapString, Map<String, String> expected, boolean lowercaseKeys, String defaultPrefix) {
    assertEquals(
        expected,
        ValueParsing.parseMapWithOptionalMappings(mapString, defaultPrefix, lowercaseKeys));
  }

  @TableTest({
    "scenario                | mapString           | reason                                                 ",
    "key only with digit     | 1header,header2:two | Illegal key only tag starting with non letter '1header'",
    "tag starting with colon | header::tag         | Illegal tag starting with non letter for key 'header'  ",
    "empty key first         | :tag                | Illegal empty key at position 0                        ",
    "empty key later         | header:tag,:tag     | Illegal empty key at position 11                       "
  })
  void rejectsInvalidMapsWithOptionalMappings(String mapString, String reason) {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> ValueParsing.parseMapWithOptionalMappings(mapString, "", true));
    assertEquals(reason, exception.getMessage());
  }

  @TableTest({
    "scenario        | value                | integers                 ",
    "single integer  | 405                  | [405]                    ",
    "range           | 400-403              | [400, 401, 402, 403]     ",
    "reversed range  | 403-400              | [400, 401, 402, 403]     ",
    "ranges and gaps | 400-401,405,410-411  | [400, 401, 405, 410, 411]",
    "whitespace      | ' 400 - 401 ,\t405 ' | [400, 401, 405]          ",
    "one digit       | 1-2                  | [1, 2]                   "
  })
  void parsesIntegerRangeSets(String value, int[] integers) {
    BitSet expected = new BitSet();
    for (int integer : integers) {
      expected.set(integer);
    }

    assertEquals(expected, ValueParsing.parseIntegerRangeSet(value));
  }

  @TableTest({
    "scenario       | value ",
    "empty          | ''    ",
    "not a number   | abc   ",
    "four digits    | 1000  ",
    "open range     | 400-  ",
    "trailing comma | '400,'",
    "negative       | -400  ",
    "double range   | 1-2-3 "
  })
  void rejectsInvalidIntegerRangeSets(String value) {
    assertThrows(NumberFormatException.class, () -> ValueParsing.parseIntegerRangeSet(value));
  }

  @TableTest({
    "scenario             | header          | tag            ",
    "empty                | ''              | ''             ",
    "blank                | '   '           | ''             ",
    "lower cased          | X-Custom-Header | x-custom-header",
    "slash and underscore | A/B_C           | a/b_c          ",
    "inner whitespace     | ' My Header '   | my_header      ",
    "other characters     | 'a.b:c!'        | a_b_c_         "
  })
  void normalizesHeaderTags(String header, String tag) {
    assertEquals(tag, ValueParsing.normalizedHeaderTag(header));
  }

  @TableTest({
    "scenario | string  | trimmed",
    "null     |         | ''     ",
    "blank    | '  '    | ''     ",
    "padded   | ' a b ' | a b    "
  })
  void trimsStrings(String string, String trimmed) {
    assertEquals(trimmed, ValueParsing.trim(string));
  }
}
