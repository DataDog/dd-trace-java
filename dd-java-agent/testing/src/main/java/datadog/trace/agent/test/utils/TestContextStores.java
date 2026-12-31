package datadog.trace.agent.test.utils;

import static datadog.trace.bootstrap.ContextStores.getContextStore;
import static datadog.trace.bootstrap.ContextStores.getContextStoreId;
import datadog.trace.agent.tooling.WeakMaps;
import datadog.trace.bootstrap.ContextStore;

/**
 * Access to runtime context stores without instrumentation advice.
 */
public final class TestContextStores {
  static {
    WeakMaps.registerAsSupplier();
  }

  private TestContextStores() {
  }

  /**
   * Returns the JVM-global store for the given types. Tests must retain their keys and remove
   * associations when finished; requesting a store does not create isolated storage.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  public static <K, C> ContextStore<K, C> testContextStore(Class<K> keyType, Class<C> contextType) {
    return (ContextStore) getContextStore(
        getContextStoreId(keyType.getName(), contextType.getName())
    );
  }
}
