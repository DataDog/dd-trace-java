// Copyright 2026 Datadog, Inc.
package datadog.trace.agent.test;

import datadog.trace.bootstrap.ContextStore;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A {@link ContextStore} that keeps its contexts in a map and counts the calls that add one, for
 * tests that call an instrumentation helper directly and assert that it creates no context.
 */
public final class CountingContextStore<K, C> implements ContextStore<K, C> {
  private final Map<K, C> contexts = new IdentityHashMap<>();
  private final AtomicInteger additions = new AtomicInteger();

  /** The number of calls that created or stored a context, whether or not one already existed. */
  public int additions() {
    return additions.get();
  }

  /** The number of contexts stored. */
  public synchronized int size() {
    return contexts.size();
  }

  @Override
  public synchronized C get(K key) {
    return contexts.get(key);
  }

  @Override
  public synchronized void put(K key, C context) {
    additions.incrementAndGet();
    contexts.put(key, context);
  }

  @Override
  public synchronized C getOrPut(K key, C context) {
    additions.incrementAndGet();
    return contexts.computeIfAbsent(key, k -> context);
  }

  @Override
  public synchronized C getOrCompute(K key, Function<? super K, C> contextFactory) {
    additions.incrementAndGet();
    return contexts.computeIfAbsent(key, contextFactory);
  }

  @Override
  public synchronized C remove(K key) {
    return contexts.remove(key);
  }
}
