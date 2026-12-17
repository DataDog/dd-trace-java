package datadog.trace.instrumentation.kafka_clients38;

import static java.lang.invoke.MethodType.methodType;
import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.trace.api.datastreams.PathwayContext;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import org.apache.kafka.clients.Metadata;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;

/**
 * Reads live Kafka header fields through getter handles supplied by metadata update advice. The
 * helper and Kafka's {@code RecordHeader} are loaded together in the application class loader.
 */
public final class RecordHeaderAccess {
  private static final Object INIT_LOCK = new Object();
  private static final RecordHeaderAccess AVAILABLE = new RecordHeaderAccess();
  private static final RecordHeaderAccess UNAVAILABLE = new RecordHeaderAccess();
  private static volatile RecordHeaderAccess access;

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

  /**
   * Call sites whose targets {@link #initialize} sets to the field getters. They and their invokers
   * are {@code static final}, allowing the JIT to inline the getter targets. Extraction uses
   * Kafka's accessors until initialization publishes all four getters.
   */
  private static final MutableCallSite KEY;

  private static final MutableCallSite KEY_BUFFER;
  private static final MutableCallSite VALUE;
  private static final MutableCallSite VALUE_BUFFER;

  private static final MethodHandle KEY_GETTER;
  private static final MethodHandle KEY_BUFFER_GETTER;
  private static final MethodHandle VALUE_GETTER;
  private static final MethodHandle VALUE_BUFFER_GETTER;

  static {
    MutableCallSite key;
    MutableCallSite keyBuffer;
    MutableCallSite value;
    MutableCallSite valueBuffer;
    MethodHandle keyGetter;
    MethodHandle keyBufferGetter;
    MethodHandle valueGetter;
    MethodHandle valueBufferGetter;
    try {
      key = getterCallSite(String.class);
      keyBuffer = getterCallSite(ByteBuffer.class);
      value = getterCallSite(byte[].class);
      valueBuffer = getterCallSite(ByteBuffer.class);
      keyGetter = key.dynamicInvoker();
      keyBufferGetter = keyBuffer.dynamicInvoker();
      valueGetter = value.dynamicInvoker();
      valueBufferGetter = valueBuffer.dynamicInvoker();
    } catch (Throwable ignored) {
      // Keep the helper usable if call-site construction or invoker linkage fails.
      key = null;
      keyBuffer = null;
      value = null;
      valueBuffer = null;
      keyGetter = null;
      keyBufferGetter = null;
      valueGetter = null;
      valueBufferGetter = null;
      access = UNAVAILABLE;
    }
    KEY = key;
    KEY_BUFFER = keyBuffer;
    VALUE = value;
    VALUE_BUFFER = valueBuffer;
    KEY_GETTER = keyGetter;
    KEY_BUFFER_GETTER = keyBufferGetter;
    VALUE_GETTER = valueGetter;
    VALUE_BUFFER_GETTER = valueBufferGetter;
  }

  private static MutableCallSite getterCallSite(Class<?> type) {
    return new MutableCallSite(methodType(type, RecordHeader.class));
  }

  private RecordHeaderAccess() {}

  public static boolean needsInitialization() {
    return access == null;
  }

  /** Resolves the field layout once, leaving extraction on Kafka's API if it is unsupported. */
  public static void initialize(MethodHandles.Lookup lookup) {
    synchronized (INIT_LOCK) {
      if (!needsInitialization()
          || (lookup.lookupClass() != RecordHeader.class && lookup.lookupClass() != Metadata.class)
          || (lookup.lookupModes() & MethodHandles.Lookup.PRIVATE) == 0) {
        return;
      }
      try {
        Class<RecordHeader> owner = RecordHeader.class;
        if (lookup.lookupClass() != owner) {
          try {
            // Both Kafka classes share a module, so no package opens to the agent are needed.
            lookup =
                (MethodHandles.Lookup)
                    MethodHandles.class
                        .getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class)
                        .invoke(null, owner, lookup);
          } catch (Throwable unavailable) {
            // If lookup transfer is unavailable, getter() tries accessible fields instead.
          }
        }
        MethodHandle key = getter(lookup, "key", String.class);
        MethodHandle keyBuffer = getter(lookup, "keyBuffer", ByteBuffer.class);
        MethodHandle value = getter(lookup, "value", byte[].class);
        MethodHandle valueBuffer = getter(lookup, "valueBuffer", ByteBuffer.class);
        KEY.setTarget(key);
        KEY_BUFFER.setTarget(keyBuffer);
        VALUE.setTarget(value);
        VALUE_BUFFER.setTarget(valueBuffer);
        // Make all getter targets visible before publishing AVAILABLE to extraction threads.
        MutableCallSite.syncAll(new MutableCallSite[] {KEY, KEY_BUFFER, VALUE, VALUE_BUFFER});
        access = AVAILABLE;
      } catch (Throwable e) {
        access = UNAVAILABLE;
      }
    }
  }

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
    RecordHeaderAccess current = access;
    return current == UNAVAILABLE ? null : current;
  }

  /**
   * The header's key: the decoded key if there is one, a known name's constant if the key bytes
   * spell one, otherwise {@link Header#key()}.
   */
  String key(RecordHeader header) {
    try {
      String key = (String) KEY_GETTER.invokeExact(header);
      if (key != null) {
        return key;
      }
      ByteBuffer buffer = (ByteBuffer) KEY_BUFFER_GETTER.invokeExact(header);
      // Kafka 4.4 adds support for concurrent header reads. Use key() for direct/read-only buffers
      // so Kafka's synchronization protects their temporary position changes during decoding.
      if (buffer != null && buffer.hasArray()) {
        String known = knownKey(buffer);
        if (known != null) {
          return known;
        }
      }
      return header.key();
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError("Kafka key getter threw a checked exception", e);
    }
  }

  /**
   * The header's value decoded as UTF-8, or null if the header has no value. Decodes from the
   * copied array if there is one, otherwise from the buffer's backing array; a buffer without an
   * accessible array goes through {@link Header#value()}.
   */
  String utf8Value(RecordHeader header) {
    try {
      byte[] value = (byte[]) VALUE_GETTER.invokeExact(header);
      if (value == null) {
        ByteBuffer buffer = (ByteBuffer) VALUE_BUFFER_GETTER.invokeExact(header);
        if (buffer == null) {
          // no value, or value() ran in between and moved the buffer into the array
          value = (byte[]) VALUE_GETTER.invokeExact(header);
        } else if (buffer.hasArray()) {
          return new String(
              buffer.array(), buffer.arrayOffset() + buffer.position(), buffer.remaining(), UTF_8);
        } else {
          value = header.value();
        }
      }
      return value == null ? null : new String(value, UTF_8);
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
