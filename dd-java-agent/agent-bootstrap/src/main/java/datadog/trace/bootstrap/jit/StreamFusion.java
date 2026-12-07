package datadog.trace.bootstrap.jit;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The parts of stream fusion that must be shared across class loaders or need JDK access.
 *
 * <p>Everything a rewritten class calls lives in a helper the agent injects into that class's own
 * loader before rewriting it ({@code FusedStreams} in agent-tooling). The helper calls this class
 * only from inside exception handlers, so if it can't be reached, fused code falls back to the
 * original pipeline instead of failing.
 *
 * <ul>
 *   <li>The site registry: class bytes generated for each call site, kept until the site's first
 *       call defines its class. It holds names and bytes only, never a {@code Class}, so it can't
 *       keep a loader alive.
 *   <li>Reads of private JDK fields, opened to this module by the agent on 9+.
 *   <li>A count of failed links, which turns fusion off for the rest of the JVM's life once it
 *       passes a limit.
 * </ul>
 */
public final class StreamFusion {
  private StreamFusion() {}

  /** A generated site class, kept until its first call defines it. */
  public static final class Site {
    public final String binaryName;
    public final byte[] bytes;

    Site(String binaryName, byte[] bytes) {
      this.binaryName = binaryName;
      this.bytes = bytes;
    }
  }

  /** Keyed weakly by class loader; values hold no reference to the loader or its classes. */
  private static final Map<ClassLoader, Map<Integer, Site>> SITES = new WeakHashMap<>();

  private static final AtomicInteger FAILED_LINKS = new AtomicInteger();

  /**
   * Registers the class generated for a call site, once the rewrite of the class containing it has
   * succeeded and before that class is defined.
   */
  public static void register(
      ClassLoader loader, int siteId, String binaryName, byte[] classBytes) {
    sitesFor(loader).put(siteId, new Site(binaryName, classBytes));
  }

  /** Removes and returns the site registered for {@code siteId}, or null. */
  public static Site take(ClassLoader loader, int siteId) {
    Map<Integer, Site> sites;
    synchronized (SITES) {
      sites = SITES.get(loader);
    }
    return sites == null ? null : sites.remove(siteId);
  }

  private static Map<Integer, Site> sitesFor(ClassLoader loader) {
    synchronized (SITES) {
      Map<Integer, Site> sites = SITES.get(loader);
      if (sites == null) {
        sites = new ConcurrentHashMap<>();
        SITES.put(loader, sites);
      }
      return sites;
    }
  }

  /** Records a call site that couldn't be linked to its generated class. */
  public static void recordFailedLink() {
    FAILED_LINKS.incrementAndGet();
  }

  /** Number of call sites that couldn't be linked to their generated class. */
  public static int failedLinks() {
    return FAILED_LINKS.get();
  }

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
