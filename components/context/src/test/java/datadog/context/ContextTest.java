package datadog.context;

import static datadog.context.Context.root;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ContextTest {
  static final ContextKey<String> STRING_KEY = ContextKey.named("string-key");
  static final ContextKey<Boolean> BOOLEAN_KEY = ContextKey.named("boolean-key");
  static final ContextKey<Float> FLOAT_KEY = ContextKey.named("float-key");
  static final ContextKey<Long> LONG_KEY = ContextKey.named("long-key");

  @Test
  void testRoot() {
    // Test root is always the same
    Context root = root();
    assertSame(root, root(), "Root context should be consistent");
    // Test root is not mutated
    String stringValue = "value";
    root.with(STRING_KEY, stringValue);
    assertSame(root, root(), "Root context should be immutable");
  }

  static Stream<Context> contextImplementations() {
    SingletonContext singletonContext = new SingletonContext(ContextKey.named("test").index, true);
    IndexedContext indexedContext = new IndexedContext(new Object[0]);
    return Stream.of(Context.root(), singletonContext, indexedContext);
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testWith(Context context) {
    // Test accessing non-set value
    assertNull(context.get(STRING_KEY));
    // Test retrieving value
    String stringValue = "value";
    Context context1 = context.with(STRING_KEY, stringValue);
    assertEquals(stringValue, context1.get(STRING_KEY));
    // Test overriding value
    String stringValue2 = "value2";
    Context context2 = context1.with(STRING_KEY, stringValue2);
    assertEquals(stringValue2, context2.get(STRING_KEY));
    // Test clearing value
    Context context3 = context2.with(STRING_KEY, null);
    assertNull(context3.get(STRING_KEY));
    // Test null key handling
    assertThrows(
        NullPointerException.class, () -> context.with(null, "test"), "Context forbids null keys");
    // Test null value handling
    assertDoesNotThrow(
        () -> context.with(BOOLEAN_KEY, null), "Null value should not throw exception");
    // Test null implicitly keyed value handling - should preserve existing context, not discard it
    Context withNull = context1.with((ImplicitContextKeyed) null);
    assertSame(context1, withNull, "Null implicitly keyed value should preserve existing context");
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testWithPair(Context context) {
    // Test retrieving value
    String stringValue = "value";
    Context context1 = context.with(BOOLEAN_KEY, false, STRING_KEY, stringValue);
    assertEquals(stringValue, context1.get(STRING_KEY));
    assertEquals(false, context1.get(BOOLEAN_KEY));
    // Test overriding value
    String stringValue2 = "value2";
    Context context2 = context1.with(STRING_KEY, stringValue2, BOOLEAN_KEY, true);
    assertEquals(stringValue2, context2.get(STRING_KEY));
    assertEquals(true, context2.get(BOOLEAN_KEY));
    // Test clearing value
    Context context3 = context2.with(BOOLEAN_KEY, null, STRING_KEY, null);
    assertNull(context3.get(STRING_KEY));
    assertNull(context3.get(BOOLEAN_KEY));
    // Test null key handling
    assertThrows(
        NullPointerException.class,
        () -> context.with(null, "test", STRING_KEY, "test"),
        "Context forbids null keys");
    assertThrows(
        NullPointerException.class,
        () -> context.with(STRING_KEY, "test", null, "test"),
        "Context forbids null keys");
    // Test null value handling
    assertDoesNotThrow(
        () -> context.with(BOOLEAN_KEY, null, STRING_KEY, "test"),
        "Null value should not throw exception");
    assertDoesNotThrow(
        () -> context.with(STRING_KEY, "test", BOOLEAN_KEY, null),
        "Null value should not throw exception");
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testGet(Context original) {
    // Setup context
    String value = "value";
    Context context = original.with(STRING_KEY, value);
    // Test null key handling
    assertThrows(NullPointerException.class, () -> context.get(null), "Context forbids null keys");
    // Test unset key
    assertNull(context.get(BOOLEAN_KEY), "Missing key expected to return null");
    // Test set key
    assertEquals(value, context.get(STRING_KEY), "Value expected to be retrieved");
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testEqualsAndHashCodeUseIdentity(Context context) {
    Context context1 = context.with(STRING_KEY, "value");
    Context context2 = context.with(STRING_KEY, "value");
    Context context3 = context.with(STRING_KEY, "value    ".trim());

    assertNotEquals(context1, context2);
    assertNotEquals(context2, context1);
    assertNotEquals(context1, context3);
    assertEquals(System.identityHashCode(context), context.hashCode());
    assertEquals(System.identityHashCode(context1), context1.hashCode());
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testToString(Context context) {
    String debugString = context.toString();
    assertNotNull(debugString, "Context string representation should not be null");
    assertTrue(
        debugString.contains(context.getClass().getSimpleName()),
        "Context string representation should contain implementation name");
  }

  @ParameterizedTest
  @MethodSource("contextImplementations")
  void testWithSameValueReturnsThis(Context context) {
    String value = "value";
    Context context1 = context.with(STRING_KEY, value);
    // storing the same value again should return the same instance
    assertSame(context1, context1.with(STRING_KEY, value));
    // storing a different value should return a new instance
    assertNotSame(context1, context1.with(STRING_KEY, "other"));
  }

  @Test
  void testInflation() {
    Context empty = root();

    Context one = empty.with(STRING_KEY, "unset").with(STRING_KEY, "one");
    Context two = one.with(BOOLEAN_KEY, false).with(BOOLEAN_KEY, true);
    Context three = two.with(FLOAT_KEY, 0.0f).with(FLOAT_KEY, 3.3f);

    assertNull(empty.get(STRING_KEY));
    assertNull(empty.get(BOOLEAN_KEY));
    assertNull(empty.get(FLOAT_KEY));
    assertNull(empty.get(LONG_KEY));

    assertEquals("one", one.get(STRING_KEY));
    assertNull(one.get(BOOLEAN_KEY));
    assertNull(one.get(FLOAT_KEY));
    assertNull(one.get(LONG_KEY));

    assertEquals("one", two.get(STRING_KEY));
    assertEquals(true, two.get(BOOLEAN_KEY));
    assertNull(two.get(FLOAT_KEY));
    assertNull(two.get(LONG_KEY));

    assertEquals("one", three.get(STRING_KEY));
    assertEquals(true, three.get(BOOLEAN_KEY));
    assertEquals(3.3f, three.get(FLOAT_KEY));
    assertNull(three.get(LONG_KEY));

    assertNotSame(empty, one);
    assertNotSame(one, two);
    assertNotSame(two, three);
  }
}
