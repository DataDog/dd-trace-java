package datadog.context.propagation;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

@FunctionalInterface
public interface CarrierSetter<C> {
  /**
   * Sets a carrier key/value pair.
   *
   * @param carrier the carrier to store key/value into.
   * @param key the key to set.
   * @param value the value to set.
   */
  void set(C carrier, String key, String value);

  /**
   * Whether this setter's carrier stores bytes, so values built as ASCII bytes should be given to
   * {@link #setAscii} rather than {@link #set}. False by default: a carrier that stores {@code
   * String}s gets {@code String} values, which callers may have cached.
   */
  default boolean prefersBytes() {
    return false;
  }

  /**
   * Sets a carrier key to an ASCII value given as bytes, such as an {@link AsciiDecimal} or {@link
   * AsciiValueBuilder#toBytes()}. Callers use it when {@link #prefersBytes()}; a setter for a
   * carrier that stores bytes can take {@code value} as it is. By default, the value is set as a
   * {@code String}. The carrier may keep {@code value}, so don't reuse it.
   *
   * @param carrier the carrier to store key/value into.
   * @param key the key to set.
   * @param value the value to set, as ASCII bytes.
   */
  default void setAscii(C carrier, String key, byte[] value) {
    set(carrier, key, new String(value, ISO_8859_1));
  }
}
