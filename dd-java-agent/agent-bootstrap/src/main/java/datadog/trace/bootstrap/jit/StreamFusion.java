package datadog.trace.bootstrap.jit;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;

/**
 * The part of stream fusion that needs JDK access: reads of private JDK fields, opened to this
 * module by the agent on 9+.
 *
 * <p>Everything a rewritten class calls lives in classes the agent defines in that class's own
 * loader before rewriting it ({@code FusedStreams} and the generated site classes, in
 * agent-tooling). They call this class only from inside exception handlers, so if it can't be
 * reached, fused code falls back to the original pipeline instead of failing.
 */
public final class StreamFusion {
  private StreamFusion() {}

  /**
   * The collection inside a {@code Collections.unmodifiable*} wrapper, or null if it can't be read.
   */
  public static Object wrapped(Object wrapper) throws Throwable {
    MethodHandle wrapped = Fields.WRAPPED;
    return wrapped == null ? null : (Object) wrapped.invokeExact(wrapper);
  }

  /**
   * Whether a stream pipeline stage has been linked to an operation, traversed or closed: 1 if so,
   * 0 if not, -1 if that can't be read.
   */
  public static int linkedOrConsumed(Object stage) throws Throwable {
    MethodHandle linkedOrConsumed = Fields.LINKED_OR_CONSUMED;
    if (linkedOrConsumed == null) {
      return -1;
    }
    return (boolean) linkedOrConsumed.invokeExact(stage) ? 1 : 0;
  }

  /**
   * Private JDK fields read by fusion. Created on first use, after the agent has opened {@code
   * java.util} and {@code java.util.stream} to this module on 9+; on 8 no opening is needed. Each
   * is null when access is denied.
   */
  private static final class Fields {
    /** {@code Collections.UnmodifiableCollection.c}, the wrapped collection. */
    static final MethodHandle WRAPPED =
        getter("java.util.Collections$UnmodifiableCollection", "c", Object.class);

    /**
     * {@code AbstractPipeline.linkedOrConsumed}, set by the first operation, traversal or close.
     */
    static final MethodHandle LINKED_OR_CONSUMED =
        getter("java.util.stream.AbstractPipeline", "linkedOrConsumed", boolean.class);

    @SuppressForbidden
    private static MethodHandle getter(String owner, String name, Class<?> type) {
      try {
        Field field = Class.forName(owner, false, null).getDeclaredField(name);
        field.setAccessible(true);
        return MethodHandles.lookup()
            .unreflectGetter(field)
            .asType(MethodType.methodType(type, Object.class));
      } catch (Throwable e) {
        return null;
      }
    }
  }
}
