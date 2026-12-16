package datadog.trace.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import datadog.config.ConfigOrigin;
import datadog.config.IntegerRangeSet;
import datadog.trace.test.junit.utils.tabletest.BoxedValueConverter;
import datadog.trace.test.junit.utils.tabletest.ConfigValueConverter;
import java.util.BitSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.converter.ConvertWith;
import org.tabletest.junit.TableTest;

public class ConfigSettingTest {

  @TableTest({
    "scenario         | key1 | value1 | origin1  | key2 | value2 | origin2  | expectedEqual",
    "equal            | key  | value  | DEFAULT  | key  | value  | DEFAULT  | true         ",
    "different key    | key  | value  | ENV      | key2 | value  | ENV      | false        ",
    "different value  | key  | value2 | JVM_PROP | key  | value  | JVM_PROP | false        ",
    "different origin | key  | value  | ENV      | key  | value  | DEFAULT  | false        "
  })
  void supportsEqualityCheck(
      String key1,
      Object value1,
      ConfigOrigin origin1,
      String key2,
      Object value2,
      ConfigOrigin origin2,
      boolean expectedEqual) {
    ConfigSetting cs1 = ConfigSetting.of(key1, value1, origin1);
    ConfigSetting cs2 = ConfigSetting.of(key2, value2, origin2);

    if (expectedEqual) {
      assertEquals(cs1.hashCode(), cs2.hashCode());
      assertEquals(cs1, cs2);
      assertEquals(cs2, cs1);
      assertEquals(cs1.toString(), cs2.toString());
    } else {
      assertNotEquals(cs1.hashCode(), cs2.hashCode());
      assertNotEquals(cs1, cs2);
      assertNotEquals(cs2, cs1);
      assertNotEquals(cs1.toString(), cs2.toString());
    }
  }

  @TableTest({
    "scenario             | key                         | value     | filteredValue",
    "api key property     | api-key                     | somevalue | <hidden>     ",
    "api key system prop  | dd.api-key                  | somevalue | <hidden>     ",
    "api key env var      | DD_API_KEY                  | somevalue | <hidden>     ",
    "application key      | application-key             | somevalue | <hidden>     ",
    "application alias    | DD_APP_KEY                  | somevalue | <hidden>     ",
    "otlp traces headers  | otlp.traces.headers         | somevalue | <hidden>     ",
    "profiling API key    | profiling.api-key           | somevalue | <hidden>     ",
    "profiling APIKEY     | profiling.apikey            | somevalue | <hidden>     ",
    "profiling API env    | DD_PROFILING_API_KEY        | somevalue | <hidden>     ",
    "profiling APIKEY env | DD_PROFILING_APIKEY         | somevalue | <hidden>     ",
    "proxy password       | profiling.proxy.password    | somevalue | <hidden>     ",
    "session token prop   | test.agent.session.token    | somevalue | <hidden>     ",
    "session token env    | DD_TEST_AGENT_SESSION_TOKEN | somevalue | <hidden>     ",
    "non-sensitive key    | some.other.key              | somevalue | somevalue    "
  })
  void filtersKeyValues(String key, String value, String filteredValue) {
    assertEquals(filteredValue, ConfigSetting.of(key, value, ConfigOrigin.DEFAULT).stringValue());
  }

  @TableTest({
    "scenario      | key                  | normalized          ",
    "property name | api-key              | DD_API_KEY          ",
    "dd env var    | DD_PROFILING_API_KEY | DD_PROFILING_API_KEY",
    "otel env var  | OTEL_SERVICE_NAME    | OTEL_SERVICE_NAME   "
  })
  void storesNormalizedKeyName(String key, String normalized) {
    assertEquals(normalized, ConfigSetting.of(key, "v", ConfigOrigin.DEFAULT).key);
  }

  @TableTest({
    "scenario | value  | rendered",
    "null     |        |         ",
    "boolean  | true   | true    ",
    "boolean  | false  | false   ",
    "integer  | 1      | 1       ",
    "double   | 1.0    | 1.0     ",
    "float    | 2.33f  | 2.33    ",
    "string   | string | string  "
  })
  void supportBasicTypes(@ConvertWith(BoxedValueConverter.class) Object value, String rendered) {
    assertEquals(rendered, ConfigSetting.of("key", value, ConfigOrigin.DEFAULT).stringValue());
  }

  @TableTest({
    "scenario      | value                           | rendered              ",
    "iterable      | [1, 2, 3]                       | 1,2,3                 ",
    "decimals      | [1.0, 22.23, 3.1415]            | 1.0,22.23,3.1415      ",
    "map           | [a: 1, b: 2]                    | a:1,b:2               ",
    "empty list    | []                              | ''                    ",
    "empty map     | [:]                             | ''                    ",
    "bitset ranges | bits(33, 200-300, 303, 400-500) | 33,200-300,303,400-500"
  })
  void convertIterableMapAndBitSetToString(
      @ConvertWith(ConfigValueConverter.class) Object value, String rendered) {
    assertEquals(rendered, ConfigSetting.of("key", value, ConfigOrigin.DEFAULT).stringValue());
  }

  @Test
  void rendersIntegerRangeSetsAsBitSets() {
    BitSet bits = new BitSet();
    bits.set(33);
    bits.set(400, 500);

    String rendered =
        ConfigSetting.of("key", IntegerRangeSet.of(bits), ConfigOrigin.DEFAULT).stringValue();

    assertEquals("33,400-500", rendered);
    assertEquals(ConfigSetting.of("key", bits, ConfigOrigin.DEFAULT).stringValue(), rendered);
  }
}
