package datadog.trace.bootstrap.instrumentation.java.concurrent;

import datadog.trace.bootstrap.ContextStore;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** A context store that keeps contexts in a map, in place of the fields that the agent injects. */
final class MapContextStore<K, C> implements ContextStore<K, C> {
  private final Map<K, C> contexts = new ConcurrentHashMap<>();

  @Override
  public C get(K key) {
    return contexts.get(key);
  }

  @Override
  public void put(K key, C context) {
    contexts.put(key, context);
  }

  @Override
  public C getOrPut(K key, C context) {
    C existing = contexts.putIfAbsent(key, context);
    return existing != null ? existing : context;
  }

  @Override
  public C getOrCompute(K key, Function<? super K, C> contextFactory) {
    return contexts.computeIfAbsent(key, contextFactory);
  }

  @Override
  public C remove(K key) {
    return contexts.remove(key);
  }
}
