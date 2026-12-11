package datadog.context;

import static datadog.context.ContextProviders.binder;
import static datadog.context.ContextProviders.manager;

import javax.annotation.Nullable;

/**
 * Immutable context scoped to an execution unit or carrier object.
 *
 * <p>There are three ways to get a Context instance:
 *
 * <ul>
 *   <li>The first one is to retrieve the one from the current execution unit using {@link
 *       #current()}. A Context instance can be marked as current using {@link #attach()} within the
 *       execution unit.
 *   <li>The second one is to retrieve one from a carrier object using {@link #from(Object
 *       carrier)}. A Context instance would need to be attached to the carrier first using {@link
 *       #attachTo(Object carrier)} attached.
 *   <li>Finally, the third option is to get the default root Context instance calling {@link
 *       #root()}.
 * </ul>
 *
 * <p>When there is no context attached to the current execution unit, {@link #current()} will
 * return the root context. Similarly, {@link #from(Object carrier)} will return the root context
 * when there is no context attached to the carrier.
 *
 * <p>From a {@link Context} instance, each value is stored and retrieved by its {@link ContextKey},
 * using {@link #with(ContextKey key, Object value)} to store a value (creating a new immutable
 * {@link Context} instance), and {@link #get(ContextKey)} to retrieve it. {@link ContextKey}s
 * represent product of functional areas, and should be created sparingly.
 *
 * <p>{@link Context} instances are thread safe as they are immutable (including their {@link
 * ContextKey}) but the value they hold may themselves be mutable.
 *
 * @see ContextKey
 */
public interface Context extends ContextHandle {
  /**
   * Returns the root context.
   *
   * @return the initial local context that all contexts extend.
   */
  static Context root() {
    return EmptyContext.INSTANCE;
  }

  /**
   * Returns the context attached to the current execution unit.
   *
   * @return the attached context; {@link #root()} if there is none.
   */
  static Context current() {
    return manager().current();
  }

  /**
   * Attaches this context to the current execution unit.
   *
   * @return a scope to be closed when the context is invalid.
   */
  default ContextScope attach() {
    return manager().attach(this);
  }

  /**
   * Attaches this context to the current execution unit for manual instrumentation.
   *
   * <p>Inherits the current capture flag. Closing the scope restores the previous flag unless this
   * context was already current.
   *
   * @return a scope to be closed when the context is invalid.
   */
  default ContextScope manualAttach() {
    return manager().manualAttach(this);
  }

  /**
   * Saves this context and the current execution unit's flags for a later {@link #swap}.
   *
   * <p>The current context and flags stay unchanged. A checkpoint does not keep a trace open. If
   * you need a continuation for propagation to asynchronous work, capture it from this context.
   *
   * <p>Handles returned by {@link #swap} are already checkpointed.
   *
   * @return a handle to this context and any saved flags.
   */
  default ContextHandle checkpoint() {
    return manager().checkpoint(this);
  }

  /**
   * Returns the context attached to the given carrier object.
   *
   * @param carrier the carrier object to get the context from.
   * @return the attached context; {@link #root()} if there is none.
   */
  static Context from(Object carrier) {
    return binder().from(carrier);
  }

  /**
   * Attaches this context to the given carrier object.
   *
   * @param carrier the object to carry the context.
   */
  default void attachTo(Object carrier) {
    binder().attachTo(carrier, this);
  }

  /**
   * Detaches the context attached to the given carrier object, leaving it context-less.
   *
   * @param carrier the carrier object to detach its context from.
   * @return the previously attached context; {@link #root()} if there was none.
   */
  static Context detachFrom(Object carrier) {
    return binder().detachFrom(carrier);
  }

  /**
   * Captures this context in a continuation for propagation to asynchronous work.
   *
   * @return a continuation for this context, or a no-op continuation if capture is disabled.
   */
  default ContextContinuation capture() {
    return manager().capture(this);
  }

  /**
   * Returns whether the current execution unit can capture contexts for asynchronous propagation.
   *
   * <p>Capture is enabled by default. Attach and swap operations still work when capture is
   * disabled.
   *
   * @return {@code true} if capture is enabled, {@code false} otherwise.
   */
  static boolean isCaptureEnabled() {
    return manager().isCaptureEnabled();
  }

  /**
   * Enables or disables context capture for asynchronous propagation in the current execution unit.
   *
   * <p>Attaching a different context enables capture. Closing that scope restores the previous
   * flag. Manual attachment inherits the current flag. Attaching the current context leaves the
   * flag unchanged, and closing that scope does not restore it.
   *
   * <p>To disable capture outside an attached scope, save the previous flag and restore it in
   * {@code finally}.
   *
   * <p>See {@link #swap()} for capture flag behavior across swaps.
   *
   * @param enabled {@code true} to allow capture, {@code false} to disable it.
   */
  static void setCaptureEnabled(boolean enabled) {
    manager().setCaptureEnabled(enabled);
  }

  /**
   * Creates a copy of this context with the given key-value set.
   *
   * <p>Existing value with the given key will be replaced. Mapping to a {@code null} value will
   * remove the key-value from the context copy.
   *
   * @param <T> the type of the value.
   * @param key the key to store the value.
   * @param value the value to store.
   * @return a new context with the key-value set.
   */
  <T> Context with(ContextKey<T> key, @Nullable T value);

  /**
   * Creates a copy of this context with the given pair of key-values.
   *
   * <p>Existing values with the given keys will be replaced. Mapping to a {@code null} value will
   * remove the key-value from the context copy.
   *
   * @param <T> the type of the first value.
   * @param <U> the type of the second value.
   * @param firstKey the first key to store the first value.
   * @param firstValue the first value to store.
   * @param secondKey the second key to store the second value.
   * @param secondValue the second value to store.
   * @return a new context with the pair of key-values set.
   */
  default <T, U> Context with(
      ContextKey<T> firstKey,
      @Nullable T firstValue,
      ContextKey<U> secondKey,
      @Nullable U secondValue) {
    return with(firstKey, firstValue).with(secondKey, secondValue);
  }

  /**
   * Creates a copy of this context with the implicit key is mapped to the value.
   *
   * @param value the value to store.
   * @return a new context with the implicitly keyed value set.
   * @see #with(ContextKey, Object)
   */
  default Context with(@Nullable ImplicitContextKeyed value) {
    if (value == null) {
      return this;
    }
    return value.storeInto(this);
  }

  /**
   * Wraps context as a scope without attaching it to the current execution unit.
   *
   * @return a scope that has no effect on execution units.
   */
  default ContextScope asScope() {
    return new NoopContextScope(this);
  }
}
