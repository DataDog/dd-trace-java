package datadog.trace.civisibility.ipc.serialization;

import static datadog.trace.civisibility.TestUtils.bitset;
import static datadog.trace.civisibility.TestUtils.nullIfToken;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class SerializerTest {
  @ParameterizedTest(name = "{0}")
  @ValueSource(ints = {
      -1,
      0,
      1,
      2,
      3,
      4,
      8,
      16,
      255,
      500,
      1000,
      2000,
      16000,
      33000,
      1000000,
      2000000000
  })
  void intSerialization(int value) {
    // given
    Serializer serializer = new Serializer();
    // when
    serializer.write(value);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(value, Serializer.readInt(buffer));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(longs = {
      -1,
      0,
      1,
      2,
      3,
      255,
      500,
      1000,
      0xABL,
      0xABCDL,
      0xABCD1234L,
      0xAB12CD34EF56A18BL,
      0xFFFFFFFFFFFFFFFFL
  })
  void longSerialization(long value) {
    // given
    Serializer serializer = new Serializer();
    // when
    serializer.write(value);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(value, Serializer.readLong(buffer));
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @NullSource
  @ValueSource(strings = {
      "",
      "a",
      "abc",
      "abcdefghabcdefghabcdefghabcdefghabcdefghabcdefghabcdefghabcdefghabcdefghabcdefghab"
      + "cdefghabcdefghabcdefgh"
  })
  void stringSerialization(String value) {
    // given
    Serializer serializer = new Serializer();
    // when
    serializer.write(value);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(value, Serializer.readString(buffer));
  }

  @TableTest({
    "scenario          | elements             ",
    "null              |                      ",
    "empty             | []                   ",
    "single element    | [a]                  ",
    "multiple elements | [a, b, c]            ",
    "null elements     | [a, null, null, null]"
  })
  void collectionOfStringSerialization(List<String> elements) {
    // given
    List<String> collection = withNulls(elements);
    Serializer serializer = new Serializer();
    // when
    serializer.write(collection);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(collection, Serializer.readStringList(buffer));
  }

  @TableTest({
    "scenario          | collection                 ",
    "null              |                            ",
    "empty             | []                         ",
    "single element    | ['123 / abc']              ",
    "multiple elements | ['123 / abc', '456 / test']"
  })
  void collectionOfPojoSerialization(List<MyPojo> collection) {
    // given
    Serializer serializer = new Serializer();
    // when
    serializer.write(collection, MyPojo::serialize);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(collection, Serializer.readList(buffer, MyPojo::deserialize));
  }

  @TableTest({
    "scenario           | entries           ",
    "null               |                   ",
    "empty              | [:]               ",
    "single entry       | [a: b]            ",
    "multiple entries   | [a: b, 1: 2]      ",
    "null key and value | [null: b, 1: null]"
  })
  void mapOfStringSerialization(Map<String, String> entries) {
    // given
    Map<String, String> map = withNulls(entries);
    Serializer serializer = new Serializer();
    // when
    serializer.write(map);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(map, Serializer.readStringMap(buffer));
  }

  @TableTest({
      "scenario           | mapType                                                      "
      + "   | entries     ",
      "empty string-keyed | {java.util.HashMap, java.util.LinkedHashMap, java.util."
      + "TreeMap} | [:]         ",
      "string-keyed       | {java.util.HashMap, java.util.LinkedHashMap, java.util."
      + "TreeMap} | [a: 1, b: 2]",
      "empty enum-keyed   | java.util.EnumMap                                            "
      + "   | [:]         ",
      "enum-keyed         | java.util.EnumMap                                            "
      + "   | [A: 1, B: 2]"
  })
  void mapDeserializationWithProvider(Class<?> mapType, Map<String, String> entries) {
    if (mapType == EnumMap.class) {
      assertMapRoundTrip(
          enumKeyed(entries),
          () -> new EnumMap<>(MyEnum.class),
          MyEnum::serialize,
          MyEnum::deserialize,
          mapType
      );
    } else {
      assertMapRoundTrip(
          entries,
          stringKeyedMapProvider(mapType),
          Serializer::write,
          Serializer::readString,
          mapType
      );
    }
  }

  @Test
  void mixedSerialization() {
    // given
    Serializer serializer = new Serializer();
    List<String> strings = Arrays.asList("a", "b", "c");
    List<MyPojo> pojos = Arrays.asList(new MyPojo(1, "a"), new MyPojo(2, "b"));
    Map<String, String> stringMap = new HashMap<>();
    stringMap.put("a", "b");
    stringMap.put("1", "2");
    // when
    serializer.write((byte) 3);
    serializer.write(123);
    serializer.write("test");
    serializer.write(456);
    serializer.write(strings);
    serializer.write(pojos, MyPojo::serialize);
    serializer.write("test2");
    serializer.write(stringMap);

    ByteBuffer buffer = ByteBuffer.allocate(serializer.length());
    serializer.flush(buffer);
    buffer.flip();
    // then
    assertEquals(3, Serializer.readByte(buffer));
    assertEquals(123, Serializer.readInt(buffer));
    assertEquals("test", Serializer.readString(buffer));
    assertEquals(456, Serializer.readInt(buffer));
    assertEquals(strings, Serializer.readStringList(buffer));
    assertEquals(pojos, Serializer.readList(buffer, MyPojo::deserialize));
    assertEquals("test2", Serializer.readString(buffer));
    assertEquals(stringMap, Serializer.readStringMap(buffer));
  }

  @TableTest({
    "scenario        | setBits                         ",
    "null            |                                 ",
    "empty           | []                              ",
    "single low bit  | [1]                             ",
    "single high bit | [999]                           ",
    "contiguous bits | [1, 2, 3]                       ",
    "sparse bits     | [1, 2, 3, 18, 157, 956, 1234567]"
  })
  void bitsetSerialization(int[] setBits) {
    // given
    BitSet bitSet = setBits != null ? bitset(setBits) : null;
    Serializer serializer = new Serializer();
    // when
    serializer.write(bitSet);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(bitSet, Serializer.readBitSet(buffer));
  }

  /**
   * Parses a {@code "number / text"} cell into a {@link MyPojo}.
   */
  @TypeConverter
  public static MyPojo toMyPojo(String value) {
    String[] parts = value.split(" / ");
    return new MyPojo(Integer.parseInt(parts[0]), parts[1]);
  }

  /**
   * Replaces {@code null} tokens with null references, as table collections cannot hold nulls.
   */
  private static List<String> withNulls(List<String> elements) {
    if (elements == null) {
      return null;
    }
    List<String> result = new ArrayList<>();
    for (String element : elements) {
      result.add(nullIfToken(element));
    }
    return result;
  }

  /**
   * Replaces {@code null} tokens with null references, as table maps cannot hold nulls.
   */
  private static Map<String, String> withNulls(Map<String, String> entries) {
    if (entries == null) {
      return null;
    }
    Map<String, String> result = new HashMap<>();
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      result.put(nullIfToken(entry.getKey()), nullIfToken(entry.getValue()));
    }
    return result;
  }

  private static <K> void assertMapRoundTrip(
      Map<K, String> map,
      Supplier<Map<K, String>> provider,
      BiConsumer<Serializer, K> keySerializer,
      Function<ByteBuffer, K> keyDeserializer,
      Class<?> expectedClass
  ) {
    // given
    Serializer serializer = new Serializer();
    // when
    serializer.write(map, keySerializer, Serializer::write);
    ByteBuffer buffer = serializer.flush();
    // then
    Map<K, String> deserializedMap =
        Serializer.readMap(buffer, provider, keyDeserializer, Serializer::readString);
    assertEquals(map, deserializedMap);
    assertEquals(expectedClass, deserializedMap.getClass());
  }

  private static Supplier<Map<String, String>> stringKeyedMapProvider(Class<?> mapType) {
    if (mapType == HashMap.class) {
      return HashMap::new;
    }
    if (mapType == LinkedHashMap.class) {
      return LinkedHashMap::new;
    }
    assertEquals(TreeMap.class, mapType);
    return TreeMap::new;
  }

  private static Map<MyEnum, String> enumKeyed(Map<String, String> entries) {
    Map<MyEnum, String> map = new EnumMap<>(MyEnum.class);
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      map.put(MyEnum.valueOf(entry.getKey()), entry.getValue());
    }
    return map;
  }

  static final class MyPojo {
    private final int number;
    private final String text;

    private MyPojo(int number, String text) {
      this.number = number;
      this.text = text;
    }

    @Override
    public String toString() {
      return number + " / " + text;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (other == null || getClass() != other.getClass()) {
        return false;
      }

      MyPojo myPojo = (MyPojo) other;
      return number == myPojo.number && Objects.equals(text, myPojo.text);
    }

    @Override
    public int hashCode() {
      int result = number;
      result = 31 * result + (text != null ? text.hashCode() : 0);
      return result;
    }

    private static void serialize(Serializer serializer, MyPojo pojo) {
      serializer.write(pojo.number);
      serializer.write(pojo.text);
    }

    private static MyPojo deserialize(ByteBuffer buffer) {
      return new MyPojo(Serializer.readInt(buffer), Serializer.readString(buffer));
    }
  }

  private enum MyEnum {
    A(1),
    B(2),
    C(3);
    public final int val;

    MyEnum(int val) {
      this.val = val;
    }

    private static void serialize(Serializer serializer, MyEnum myEnum) {
      serializer.write(myEnum.val);
    }

    private static MyEnum deserialize(ByteBuffer buffer) {
      int val = Serializer.readInt(buffer);
      for (MyEnum myEnum : values()) {
        if (myEnum.val == val) {
          return myEnum;
        }
      }
      return null;
    }
  }
}
