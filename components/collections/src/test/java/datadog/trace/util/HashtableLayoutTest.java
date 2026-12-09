package datadog.trace.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import datadog.environment.JavaVirtualMachine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openjdk.jol.info.ClassLayout;
import org.openjdk.jol.info.FieldLayout;

/**
 * Pins {@code buckets} as the first instance field of {@link Hashtable.D1} and {@link
 * Hashtable.D2}.
 *
 * <p>With a field declared ahead of it, {@code buckets} moved from offset 12 to 16 (compressed oops
 * and class pointers), and C2 stopped scalar-replacing the {@code TableCursor} in {@code cursor()}
 * loops: 24 B per iteration and about half the throughput, although the cursor code was unchanged.
 * Any unused {@code int} or {@code Object} field in that slot did the same, so the cause is the
 * offset, not a particular field. This test catches the next field added ahead of {@code buckets}.
 * It checks the field order rather than an exact offset, since the header size depends on the JVM's
 * flags.
 */
class HashtableLayoutTest {

  @BeforeAll
  static void assumeNotJ9Jvm() {
    // JOL's layout introspection relies on HotSpot internals.
    assumeFalse(JavaVirtualMachine.isJ9());
  }

  @ParameterizedTest
  @ValueSource(classes = {Hashtable.D1.class, Hashtable.D2.class})
  void bucketsIsTheFirstField(final Class<?> tableClass) {
    final ClassLayout layout = ClassLayout.parseClass(tableClass);
    FieldLayout first = null;
    for (final FieldLayout field : layout.fields()) {
      if (first == null || field.offset() < first.offset()) {
        first = field;
      }
    }
    assertEquals(
        "buckets",
        first == null ? null : first.name(),
        () -> tableClass.getSimpleName() + " layout:\n" + layout.toPrintable());
  }
}
