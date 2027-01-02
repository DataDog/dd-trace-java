package datadog.trace.core.propagation;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import datadog.context.propagation.CarrierSetter;
import java.util.Map;

/** Setters for checking which path an injector takes for a carrier. */
final class RecordingSetters {
  private RecordingSetters() {}

  /** A carrier that stores Strings: it must never be handed bytes. */
  static final CarrierSetter<Map<String, String>> STRINGS_ONLY =
      new CarrierSetter<Map<String, String>>() {
        @Override
        public void set(Map<String, String> carrier, String key, String value) {
          carrier.put(key, value);
        }

        @Override
        public void setAscii(Map<String, String> carrier, String key, byte[] value) {
          throw new AssertionError("a String carrier was handed bytes for " + key);
        }
      };

  /** A carrier that stores bytes, recording each value it gets as bytes. */
  static final class Bytes implements CarrierSetter<Map<String, String>> {
    final Map<String, String> asBytes = new java.util.HashMap<>();

    @Override
    public boolean prefersBytes() {
      return true;
    }

    @Override
    public void set(Map<String, String> carrier, String key, String value) {
      carrier.put(key, value);
    }

    @Override
    public void setAscii(Map<String, String> carrier, String key, byte[] value) {
      String decoded = new String(value, ISO_8859_1);
      asBytes.put(key, decoded);
      carrier.put(key, decoded);
    }
  }
}
