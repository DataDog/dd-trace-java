package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.context.propagation.CarrierKeys;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.util.AsciiSequence;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;

/** Reads live Kafka header fields when the helper's module has private access to Kafka. */
public final class RecordHeaderAccess {
  private static final RecordHeaderAccess ACCESS;

  /**
   * Header names the tracer reads on extraction, as written by tracers on inject. Only a fast path:
   * a key not listed here is still read, through {@link Header#key()}, so a name missing from this
   * list costs a decode, never correctness.
   */
  private static final String[] KNOWN_KEYS = {
    "x-datadog-trace-id",
    "x-datadog-parent-id",
    "x-datadog-sampling-priority",
    "x-datadog-origin",
    "x-datadog-tags",
    "traceparent",
    "tracestate",
    "baggage",
    PathwayContext.PROPAGATION_KEY_BASE64,
    KafkaDecorator.KAFKA_PRODUCED_KEY,
  };

  private static final MethodHandle KEY_GETTER;
  private static final MethodHandle KEY_BUFFER_GETTER;
  private static final MethodHandle VALUE_GETTER;
  private static final MethodHandle VALUE_BUFFER_GETTER;

  static {
    RecordHeaderAccess access;
    MethodHandle key;
    MethodHandle keyBuffer;
    MethodHandle value;
    MethodHandle valueBuffer;
    try {
      MethodHandles.Lookup lookup = MethodHandles.lookup();
      try {
        // Helpers share Kafka's class loader, but live in its unnamed module. Classpath Kafka
        // and automatic/open modules allow this; a closed named module uses public accessors.
        lookup =
            (MethodHandles.Lookup)
                MethodHandles.class
                    .getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class)
                    .invoke(null, RecordHeader.class, lookup);
      } catch (NoSuchMethodException java8) {
        // Java 8 has no modules; getter() uses accessible fields instead.
      }
      key = getter(lookup, "key", String.class);
      keyBuffer = getter(lookup, "keyBuffer", ByteBuffer.class);
      value = getter(lookup, "value", byte[].class);
      valueBuffer = getter(lookup, "valueBuffer", ByteBuffer.class);
      access = new RecordHeaderAccess();
    } catch (Throwable unavailable) {
      // Contain access, layout and linkage failures so extraction can keep using Kafka's API.
      key = null;
      keyBuffer = null;
      value = null;
      valueBuffer = null;
      access = null;
    }
    KEY_GETTER = key;
    KEY_BUFFER_GETTER = keyBuffer;
    VALUE_GETTER = value;
    VALUE_BUFFER_GETTER = valueBuffer;
    ACCESS = access;
  }

  private RecordHeaderAccess() {}

  private static MethodHandle getter(MethodHandles.Lookup lookup, String name, Class<?> type)
      throws ReflectiveOperationException {
    if (lookup.lookupClass() == RecordHeader.class) {
      return lookup.findGetter(RecordHeader.class, name, type);
    }
    Field field = RecordHeader.class.getDeclaredField(name);
    if (field.getType() != type) {
      throw new NoSuchFieldException(name);
    }
    field.setAccessible(true);
    return lookup.unreflectGetter(field);
  }

  static RecordHeaderAccess get() {
    return ACCESS;
  }

  /**
   * The header's key: the decoded String if there is one, a known name's constant if the key bytes
   * spell one, otherwise {@link Header#key()}.
   */
  String key(RecordHeader header) {
    try {
      String key = (String) KEY_GETTER.invokeExact(header);
      if (key != null) {
        return key;
      }
      ByteBuffer buffer = (ByteBuffer) KEY_BUFFER_GETTER.invokeExact(header);
      if (buffer != null && buffer.hasArray()) {
        String known = knownKey(buffer);
        if (known != null) {
          return known;
        }
      }
      // No accessible array, no known key, or key() moved the buffer: use key() so Kafka 4.4's
      // synchronization publishes the decoded key and protects direct/read-only decoding.
      return header.key();
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError("Kafka key getter threw a checked exception", e);
    }
  }

  /**
   * The header's key if {@code keys} contains it, otherwise null. An undecoded key is matched from
   * its bytes: a declared name comes back as that name's (lower-cased) constant, a prefix match is
   * decoded, and anything else is skipped without decoding it.
   */
  String key(RecordHeader header, CarrierKeys keys) {
    if (keys.isAll()) {
      return key(header);
    }
    try {
      String key = (String) KEY_GETTER.invokeExact(header);
      if (key == null) {
        ByteBuffer buffer = (ByteBuffer) KEY_BUFFER_GETTER.invokeExact(header);
        if (buffer != null && buffer.hasArray()) {
          String name = keys.nameAscii(buffer);
          if (name != null) {
            return name;
          }
          if (!keys.hasPrefixAscii(buffer) && !keys.hasNonAscii()) {
            return null;
          }
        }
        // A prefix match, a key a non-ASCII name might match, or no accessible array: decode
        // through key(), as key(RecordHeader) does.
        key = header.key();
      }
      return keys.contains(key) ? key : null;
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError("Kafka key getter threw a checked exception", e);
    }
  }

  /**
   * The header's value decoded as UTF-8, or null if the header has no value. Decodes from the
   * copied array if there is one, otherwise from the buffer's backing array; anything else goes
   * through {@link Header#value()}.
   */
  String utf8Value(RecordHeader header) {
    try {
      byte[] value = (byte[]) VALUE_GETTER.invokeExact(header);
      if (value == null) {
        ByteBuffer buffer = (ByteBuffer) VALUE_BUFFER_GETTER.invokeExact(header);
        if (buffer != null && buffer.hasArray()) {
          return new String(
              buffer.array(), buffer.arrayOffset() + buffer.position(), buffer.remaining(), UTF_8);
        }
        // No accessible array, or value() moved the buffer: use value() so Kafka 4.4's
        // synchronization publishes the decoded value and protects direct/read-only decoding.
        value = header.value();
      }
      return value == null ? null : new String(value, UTF_8);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError("Kafka value getter threw a checked exception", e);
    }
  }

  /**
   * The header's value as a view of its bytes, without copying or decoding them, or null if it
   * can't be viewed: no value, non-ASCII bytes, or no accessible array. The view shares the
   * record's buffer (the whole fetch buffer), so it must not outlive the extraction ({@link
   * AsciiSequence}).
   */
  CharSequence asciiValueView(RecordHeader header) {
    try {
      byte[] value = (byte[]) VALUE_GETTER.invokeExact(header);
      if (value != null) {
        return AsciiSequence.ofAscii(value, 0, value.length);
      }
      ByteBuffer buffer = (ByteBuffer) VALUE_BUFFER_GETTER.invokeExact(header);
      if (buffer == null || !buffer.hasArray()) {
        return null;
      }
      return AsciiSequence.ofAscii(
          buffer.array(), buffer.arrayOffset() + buffer.position(), buffer.remaining());
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError("Kafka value getter threw a checked exception", e);
    }
  }

  /** The known name whose bytes {@code buffer}'s remaining bytes are, or null. */
  private static String knownKey(ByteBuffer buffer) {
    int length = buffer.remaining();
    int start = buffer.position();
    for (String known : KNOWN_KEYS) {
      if (known.length() == length && matches(buffer, start, known)) {
        return known;
      }
    }
    return null;
  }

  private static boolean matches(ByteBuffer buffer, int start, String known) {
    // Known keys are ASCII, so compare bytes directly. Absolute reads preserve the buffer position.
    for (int i = 0, n = known.length(); i < n; i++) {
      if (buffer.get(start + i) != (byte) known.charAt(i)) {
        return false;
      }
    }
    return true;
  }
}
