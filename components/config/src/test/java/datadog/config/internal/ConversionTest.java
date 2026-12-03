package datadog.config.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.Resolution;
import java.util.Collection;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class ConversionTest {
  @TableTest({
    "scenario             | conversion           | value         | converted   ",
    "string as is         | STRING               | ' a b '       | ' a b '     ",
    "boolean              | BOOLEAN              | 1             | true        ",
    "int                  | INTEGER              | -42           | -42         ",
    "long                 | LONG                 | 4200000000    | 4200000000  ",
    "float                | FLOAT                | 42.5          | 42.5        ",
    "double               | DOUBLE               | ' 42.25 '     | 42.25       ",
    "list                 | LIST                 | ' a , b '     | [a, b]      ",
    "blank list           | LIST                 | ' '           | []          ",
    "space separated list | SPACE_SEPARATED_LIST | 'a b'         | [a, b]      ",
    "set                  | SET                  | 'b,a,b'       | [b, a]      ",
    "integer ranges       | INTEGER_RANGES       | '405,400-402' | 400-402,405 ",
    "enum                 | ENUM                 | merge         | MERGE       ",
    "map                  | MAP                  | 'a:1'         | '{a=1}'     ",
    "blank map            | MAP                  | ' '           | '{}'        ",
    "parsed               | PARSED               | value         | parsed value"
  })
  void convertsValidValues(Conversion<?> conversion, String value, String converted) {
    assertEquals(converted, String.valueOf(conversion.convert(value)));
  }

  @TableTest({
    "scenario            | conversion     | value     ",
    "boolean             | BOOLEAN        | yes       ",
    "int with whitespace | INTEGER        | ' 42'     ",
    "int too large       | INTEGER        | 4200000000",
    "long                | LONG           | 4.2       ",
    "float               | FLOAT          | abc       ",
    "double              | DOUBLE         | abc       ",
    "integer ranges      | INTEGER_RANGES | 400-      ",
    "enum                | ENUM           | last      ",
    "map                 | MAP            | 'a:b,c'   ",
    "parsed              | PARSED         | invalid   "
  })
  void rejectsInvalidValues(Conversion<?> conversion, String value) {
    assertThrows(RuntimeException.class, () -> conversion.convert(value));
  }

  @TableTest({
    "scenario             | conversion           | blankIsUnset",
    "string               | STRING               | false       ",
    "boolean              | BOOLEAN              | true        ",
    "int                  | INTEGER              | true        ",
    "long                 | LONG                 | true        ",
    "float                | FLOAT                | true        ",
    "double               | DOUBLE               | true        ",
    "list                 | LIST                 | false       ",
    "space separated list | SPACE_SEPARATED_LIST | false       ",
    "set                  | SET                  | false       ",
    "integer ranges       | INTEGER_RANGES       | false       ",
    "enum                 | ENUM                 | false       ",
    "map                  | MAP                  | false       ",
    "parsed               | PARSED               | false       "
  })
  void readsBlankValuesAsUnsetByType(Conversion<?> conversion, boolean blankIsUnset) {
    assertEquals(blankIsUnset, conversion.blankIsUnset());
  }

  @TableTest({
    "scenario | conversion",
    "list     | LIST      ",
    "set      | SET       "
  })
  void returnsUnmodifiableCollections(Conversion<?> conversion) {
    Collection<?> collection = (Collection<?>) conversion.convert("a,b");

    assertThrows(UnsupportedOperationException.class, collection::clear);
  }

  @Test
  void returnsUnmodifiableMaps() {
    Map<String, String> map = Conversion.map(MapFormat.KEY_VALUE).convert("a:1");

    assertThrows(UnsupportedOperationException.class, () -> map.put("b", "2"));
  }

  @Test
  void keepsMapFormatOfMapConversions() {
    assertSame(MapFormat.ORDERED, Conversion.map(MapFormat.ORDERED).mapFormat());
    assertNull(Conversion.STRING.mapFormat());
    assertNull(Conversion.enumOf(Resolution.class).mapFormat());
  }

  @TypeConverter
  public static Conversion<?> toConversion(String name) {
    switch (name) {
      case "STRING":
        return Conversion.STRING;
      case "BOOLEAN":
        return Conversion.BOOLEAN;
      case "INTEGER":
        return Conversion.INTEGER;
      case "LONG":
        return Conversion.LONG;
      case "FLOAT":
        return Conversion.FLOAT;
      case "DOUBLE":
        return Conversion.DOUBLE;
      case "LIST":
        return Conversion.LIST;
      case "SPACE_SEPARATED_LIST":
        return Conversion.SPACE_SEPARATED_LIST;
      case "SET":
        return Conversion.SET;
      case "INTEGER_RANGES":
        return Conversion.INTEGER_RANGES;
      case "ENUM":
        return Conversion.enumOf(Resolution.class);
      case "MAP":
        return Conversion.map(MapFormat.KEY_VALUE);
      case "PARSED":
        return Conversion.parsedBy(ConversionTest::parse);
      default:
        throw new IllegalArgumentException("Unknown conversion " + name);
    }
  }

  private static String parse(String value) {
    if ("invalid".equals(value)) {
      throw new IllegalArgumentException("Invalid value");
    }
    return "parsed " + value;
  }
}
