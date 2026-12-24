package datadog.trace.api;

import static datadog.trace.api.LoadedClasses.isLoaded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/**
 * The dense-store flag on: only {@link DenseIdStore} is loaded, so calls on an {@link IdStore} stay
 * monomorphic. The flag is read once into a static final, so this runs in its own JVM ({@code
 * ForkedTest}) with the flag set before anything reads it. The shared suites cover the dense
 * store's behavior when run with {@code DD_TRACE_EXPERIMENTAL_DENSE_TAGS_ENABLED=true}.
 */
class DenseIdStoreForkedTest {
  static {
    System.setProperty("dd.trace.experimental.dense.tags.enabled", "true");
  }

  @Test
  void onlyTheDenseStoreIsLoaded() {
    TagMap map = TagMap.create();
    map.set(KnownTags.COMPONENT, "okhttp");
    map.set("custom.tag", "custom");

    assertSame(DenseIdStore.class, map.knownStore.getClass());
    assertSame(DenseIdStore.class, TagMap.EMPTY.knownStore.getClass());
    assertEquals("okhttp", map.getObject(KnownTags.COMPONENT_NAME));
    assertFalse(isLoaded("datadog.trace.api.HashIdStore"));
  }
}
