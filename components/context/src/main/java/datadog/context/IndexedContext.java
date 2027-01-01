package datadog.context;

import static java.lang.Math.max;
import static java.util.Arrays.copyOfRange;
import static java.util.Objects.requireNonNull;

import java.util.Arrays;
import javax.annotation.Nullable;

/** {@link Context} containing many values. */
final class IndexedContext implements SelfScopedContext {
  final Object[] store;

  IndexedContext(Object[] store) {
    this.store = store;
  }

  @Override
  @Nullable
  @SuppressWarnings("unchecked")
  public <T> T get(ContextKey<T> key) {
    requireNonNull(key, "Context key cannot be null");
    int index = key.index;
    return index < this.store.length ? (T) this.store[index] : null;
  }

  @Override
  public <T> Context with(ContextKey<T> key, @Nullable T value) {
    requireNonNull(key, "Context key cannot be null");
    int index = key.index;
    if (index < this.store.length && this.store[index] == value) {
      return this;
    }
    Object[] newStore = copyOfRange(this.store, 0, max(this.store.length, index + 1));
    newStore[index] = value;
    return new IndexedContext(newStore);
  }

  @Override
  public String toString() {
    return "IndexedContext{store=" + Arrays.toString(this.store) + '}';
  }
}
