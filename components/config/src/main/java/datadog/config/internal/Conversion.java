package datadog.config.internal;

import static datadog.config.internal.ValueParsing.parseEnum;
import static datadog.config.internal.ValueParsing.parseIntegerRangeSet;
import static datadog.config.internal.ValueParsing.parseList;
import static java.util.Collections.unmodifiableMap;
import static java.util.Collections.unmodifiableSet;

import datadog.config.IntegerRangeSet;
import datadog.config.ValueParser;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Converts the raw value of a key to its type, and tells whether resolution reads a blank raw value
 * as unset. Every conversion returns immutable values.
 *
 * <p>A raw value that does not convert is invalid. {@link ConfigResolver} skips invalid values the
 * same way whatever the conversion.
 *
 * @param <T> the type of the converted value
 */
public final class Conversion<T> {
  /** A string, as is. */
  public static final Conversion<String> STRING = parsedBy(value -> value);

  /** A boolean, as {@link ValueParsing#parseBoolean} parses it. */
  public static final Conversion<Boolean> BOOLEAN = unsetWhenBlank(ValueParsing::parseBoolean);

  /** A decimal {@code int}. */
  public static final Conversion<Integer> INTEGER = unsetWhenBlank(Integer::valueOf);

  /** A decimal {@code long}. */
  public static final Conversion<Long> LONG = unsetWhenBlank(Long::valueOf);

  /** A decimal {@code float}. */
  public static final Conversion<Float> FLOAT = unsetWhenBlank(Float::valueOf);

  /** A decimal {@code double}. */
  public static final Conversion<Double> DOUBLE = unsetWhenBlank(Double::valueOf);

  /** A comma-separated list, each item trimmed. */
  public static final Conversion<List<String>> LIST = parsedBy(value -> parseList(value, ','));

  /** A space-separated list. */
  public static final Conversion<List<String>> SPACE_SEPARATED_LIST =
      parsedBy(value -> parseList(value, ' '));

  /** A comma-separated set, each item trimmed. */
  public static final Conversion<Set<String>> SET =
      parsedBy(value -> unmodifiableSet(new LinkedHashSet<>(parseList(value, ','))));

  /** Integer ranges, as {@link ValueParsing#parseIntegerRangeSet} parses them. */
  public static final Conversion<IntegerRangeSet> INTEGER_RANGES =
      parsedBy(value -> IntegerRangeSet.of(parseIntegerRangeSet(value)));

  private final ValueParser<T> parser;
  private final boolean blankIsUnset;
  @Nullable private final MapFormat mapFormat;

  private Conversion(ValueParser<T> parser, boolean blankIsUnset, @Nullable MapFormat mapFormat) {
    this.parser = parser;
    this.blankIsUnset = blankIsUnset;
    this.mapFormat = mapFormat;
  }

  private static <T> Conversion<T> unsetWhenBlank(ValueParser<T> parser) {
    return new Conversion<>(parser, true, null);
  }

  /**
   * Returns the conversion of an enum: constant names ignore case, and {@code /} reads as {@code
   * _}.
   *
   * @param type the enum type
   * @param <E> the enum type
   * @return the conversion to the constants of the enum
   */
  public static <E extends Enum<E>> Conversion<E> enumOf(Class<E> type) {
    return parsedBy(value -> parseEnum(type, value));
  }

  /**
   * Returns the conversion of a map, which {@link datadog.config.Resolution#MERGE} can also merge
   * across sources.
   *
   * @param format the format of the map
   * @return the conversion to an unmodifiable map
   */
  public static Conversion<Map<String, String>> map(MapFormat format) {
    return new Conversion<>(value -> unmodifiableMap(format.parse(value)), false, format);
  }

  /**
   * Returns the conversion of a parser, for types that the built-in conversions do not cover.
   *
   * @param parser the parser, which signals invalid values by throwing
   * @param <T> the type of the converted value
   * @return the conversion with the parser
   */
  public static <T> Conversion<T> parsedBy(ValueParser<T> parser) {
    return new Conversion<>(parser, false, null);
  }

  /**
   * Converts a raw value.
   *
   * @param value the raw value
   * @return the converted value, or {@code null} if the parser gave none
   * @throws RuntimeException if the raw value is invalid
   */
  @Nullable
  T convert(String value) {
    return this.parser.parse(value);
  }

  /**
   * Tells whether a blank raw value counts as unset, as for booleans and numbers, rather than as a
   * value to convert.
   *
   * @return whether resolution skips sources that set a blank value
   */
  boolean blankIsUnset() {
    return this.blankIsUnset;
  }

  /**
   * Returns the format of map values, which merges need.
   *
   * @return the map format, or {@code null} if this conversion is not to a map
   */
  @Nullable
  MapFormat mapFormat() {
    return this.mapFormat;
  }
}
