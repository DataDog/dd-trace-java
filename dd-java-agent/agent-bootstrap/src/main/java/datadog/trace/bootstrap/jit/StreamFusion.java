package datadog.trace.bootstrap.jit;

import static java.util.Arrays.asList;
import static java.util.Objects.requireNonNull;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;
import java.util.stream.BaseStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Runtime support for fused stream pipelines.
 *
 * <p>A rewritten pipeline calls {@link #source} where it used to call {@code stream()}, one hook
 * per intermediate operation at the operation's original position, and an {@code invokedynamic}
 * terminal linked by {@link #bootstrap} to a class generated for that call site. Sources that are
 * trusted JDK collections are fused; any other source runs the original stream operations at their
 * original points through a {@link Fallback}, so user code observes the same calls in the same
 * order.
 */
public final class StreamFusion {
  private StreamFusion() {}

  /**
   * Site classes of one class loader: generated but not yet defined, and already defined. Holds
   * nothing that refers back to the loader, so it doesn't keep the loader alive.
   */
  private static final class LoaderSites {
    final Map<Integer, String> names = new ConcurrentHashMap<>();
    final Map<Integer, byte[]> bytes = new ConcurrentHashMap<>();
    final Map<Integer, WeakReference<Class<?>>> defined = new ConcurrentHashMap<>();

    /**
     * Serializes defining this loader's site classes; registration never takes it, because it can
     * run while class loading holds the loader's own lock.
     */
    final Object defineLock = new Object();
  }

  /** Keyed weakly by class loader, so fused sites never keep an application loader alive. */
  private static final Map<ClassLoader, LoaderSites> SITES = new WeakHashMap<>();

  /**
   * JDK collections whose {@code stream()} is {@code Collection.stream()} and whose own spliterator
   * binds late (or covers immutable data), so traversing it later is the same as traversing it at
   * {@code stream()}.
   */
  private static final Set<Class<?>> TRUSTED = new HashSet<>();

  /**
   * {@code Collections.unmodifiable*} wrappers whose {@code stream()} and {@code spliterator()}
   * both just delegate to the wrapped collection (JDK 8-25). A wrapper is as trusted as what it
   * wraps. {@code UnmodifiableEntrySet} wraps each entry, so it is not listed.
   */
  private static final Set<Class<?>> WRAPPERS = new HashSet<>();

  /** Wrappers nest only when callers wrap wrappers on old JDKs; deeper chains just fall back. */
  private static final int MAX_WRAPPER_DEPTH = 4;

  /**
   * {@code Lookup.defineClass(byte[])} on 9+: a normal class in the caller's package and loader.
   */
  private static final MethodHandle LOOKUP_DEFINE;

  /** Java 8 fallback: {@code ClassLoader.defineClass}, looked up once. */
  private static final Method LOADER_DEFINE;

  static {
    TRUSTED.add(ArrayList.class);
    TRUSTED.add(LinkedList.class);
    TRUSTED.add(HashSet.class);
    TRUSTED.add(LinkedHashSet.class);
    TRUSTED.add(asList(1).getClass());
    for (String name :
        new String[] {
          "java.util.ImmutableCollections$List12",
          "java.util.ImmutableCollections$ListN",
          "java.util.ImmutableCollections$Set12",
          "java.util.ImmutableCollections$SetN",
          // map views: Collection.stream(), and late-binding (or iterator-based) spliterators
          "java.util.HashMap$KeySet",
          "java.util.HashMap$Values",
          "java.util.HashMap$EntrySet",
          "java.util.LinkedHashMap$LinkedKeySet",
          "java.util.LinkedHashMap$LinkedValues",
          "java.util.LinkedHashMap$LinkedEntrySet"
        }) {
      try {
        TRUSTED.add(Class.forName(name, false, null)); // JDK class, no initialization
      } catch (ClassNotFoundException ignored) {
        // not present on every JDK (the immutable collections arrived in Java 9)
      }
    }
    for (String name :
        new String[] {
          "java.util.Collections$UnmodifiableCollection",
          "java.util.Collections$UnmodifiableSet",
          "java.util.Collections$UnmodifiableSortedSet",
          "java.util.Collections$UnmodifiableNavigableSet",
          "java.util.Collections$UnmodifiableList",
          "java.util.Collections$UnmodifiableRandomAccessList",
          "java.util.Collections$UnmodifiableSequencedCollection",
          "java.util.Collections$UnmodifiableSequencedSet"
        }) {
      try {
        WRAPPERS.add(Class.forName(name, false, null));
      } catch (ClassNotFoundException ignored) {
        // the sequenced wrappers arrived in Java 21
      }
    }

    MethodHandle lookupDefine = null;
    Method loaderDefine = null;
    try {
      lookupDefine =
          MethodHandles.publicLookup()
              .findVirtual(
                  MethodHandles.Lookup.class,
                  "defineClass",
                  MethodType.methodType(Class.class, byte[].class));
    } catch (NoSuchMethodException | IllegalAccessException e) {
      loaderDefine = loaderDefineMethod();
    }
    LOOKUP_DEFINE = lookupDefine;
    LOADER_DEFINE = loaderDefine;
  }

  @SuppressForbidden // Java 8 only: no Lookup.defineClass, so define through the class loader
  private static Method loaderDefineMethod() {
    try {
      Method method =
          ClassLoader.class.getDeclaredMethod(
              "defineClass",
              String.class,
              byte[].class,
              int.class,
              int.class,
              ProtectionDomain.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /** {@code java.util.stream.ReferencePipeline$Head}: what {@code Collection.stream()} returns. */
  private static final Class<?> HEAD = jdkClass("java.util.stream.ReferencePipeline$Head");

  private static Class<?> jdkClass(String name) {
    try {
      return Class.forName(name, false, null);
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /**
   * True if no operation has been applied to the head, and it has been neither traversed nor
   * closed. A used head falls back, so its {@code IllegalStateException} comes from the first
   * operation, as in the original. False if the flag can't be read.
   */
  private static boolean isUnused(BaseStream<?, ?> head) {
    MethodHandle linkedOrConsumed = Fields.LINKED_OR_CONSUMED;
    if (linkedOrConsumed == null) {
      return false;
    }
    try {
      return !(boolean) linkedOrConsumed.invokeExact((Object) head);
    } catch (Throwable e) {
      return false;
    }
  }

  /**
   * An untrusted collection whose {@code stream()}, called at its original point, returned an
   * unused sequential pipeline head. The pipeline is fused over that head's source spliterator,
   * which is taken only at the terminal and without calling it, just as the stream implementation
   * does.
   */
  public static final class Headed {
    final BaseStream<?, ?> stream;

    Headed(BaseStream<?, ?> stream) {
      this.stream = stream;
    }
  }

  /** Holds the real stream for sources that aren't fused; operations are applied as they occur. */
  public static final class Fallback {
    public BaseStream<?, ?> stream;

    Fallback(BaseStream<?, ?> stream) {
      this.stream = stream;
    }
  }

  /**
   * Registers the class generated for a call site, once the rewrite of the class containing it has
   * succeeded and before that class is defined.
   */
  public static void register(
      ClassLoader loader, int siteId, String binaryName, byte[] classBytes) {
    LoaderSites sites = sitesFor(loader, true);
    sites.names.put(siteId, binaryName);
    sites.bytes.put(siteId, classBytes);
  }

  /** Number of site classes defined and still alive, i.e. fused sites that have run. */
  public static int definedSites() {
    int count = 0;
    synchronized (SITES) {
      for (LoaderSites sites : SITES.values()) {
        for (WeakReference<Class<?>> site : sites.defined.values()) {
          if (site.get() != null) {
            count++;
          }
        }
      }
    }
    return count;
  }

  private static LoaderSites sitesFor(ClassLoader loader, boolean create) {
    synchronized (SITES) {
      LoaderSites sites = SITES.get(loader);
      if (sites == null && create) {
        sites = new LoaderSites();
        SITES.put(loader, sites);
      }
      return sites;
    }
  }

  /**
   * Replaces {@code collection.stream()}. The collection is non-null here; a null source runs the
   * original instruction instead, so its exception is unchanged.
   */
  public static Object source(Object collection) {
    Class<?> type = collection.getClass();
    if (TRUSTED.contains(type) || (WRAPPERS.contains(type) && wrapsTrusted(collection))) {
      return collection;
    }
    // any other collection: its stream() runs here, at the original point, with whatever side
    // effects it has; if that produced a plain sequential head, the rest can still be fused
    BaseStream<?, ?> stream = ((Collection<?>) collection).stream();
    if (stream != null && stream.getClass() == HEAD && !stream.isParallel() && isUnused(stream)) {
      return new Headed(stream);
    }
    return new Fallback(stream);
  }

  /**
   * The spliterator a fused pipeline traverses: a trusted collection's own, or a head's source
   * spliterator, handed over without any call on it.
   */
  public static Spliterator<?> spliterator(Object source) {
    return source instanceof Headed
        ? ((Headed) source).stream.spliterator()
        : ((Collection<?>) source).spliterator();
  }

  /** The stream a replayed pipeline starts from: the head already created, or a new one. */
  public static BaseStream<?, ?> stream(Object source) {
    return source instanceof Headed ? ((Headed) source).stream : ((Collection<?>) source).stream();
  }

  /**
   * True if an unmodifiable wrapper (possibly nested) wraps a trusted collection. Its {@code
   * stream()} then streams the wrapped collection's own spliterator, which is the wrapper's {@code
   * spliterator()}, so fusing the wrapper traverses exactly what the original pipeline would.
   */
  private static boolean wrapsTrusted(Object wrapper) {
    MethodHandle wrapped = Fields.WRAPPED;
    if (wrapped == null) {
      return false; // no access to the wrapped collection: keep falling back
    }
    Object current = wrapper;
    for (int depth = 0; depth < MAX_WRAPPER_DEPTH; depth++) {
      Object inner;
      try {
        inner = (Object) wrapped.invokeExact(current);
      } catch (Throwable e) {
        return false;
      }
      if (inner == null) {
        return false;
      }
      Class<?> type = inner.getClass();
      if (TRUSTED.contains(type)) {
        return true;
      }
      if (!WRAPPERS.contains(type)) {
        return false;
      }
      current = inner;
    }
    return false;
  }

  /**
   * Private JDK fields read by fusion. Created on first use, after the agent has opened {@code
   * java.util} and {@code java.util.stream} to this module on 9+; on 8 no opening is needed. Each
   * is null when access is denied: wrappers are then not trusted, and pipeline heads not fused.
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

  // Intermediate operations, called at their original positions: the same null check as the JDK
  // operation when fused, or the real operation on the real stream when falling back.

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void filter(Object source, Object predicate) {
    if (source instanceof Fallback) {
      Fallback fallback = (Fallback) source;
      fallback.stream = ((Stream) fallback.stream).filter((Predicate) predicate);
    } else {
      requireNonNull(predicate);
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void map(Object source, Object mapper) {
    if (source instanceof Fallback) {
      Fallback fallback = (Fallback) source;
      fallback.stream = ((Stream) fallback.stream).map((Function) mapper);
    } else {
      requireNonNull(mapper);
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void mapToInt(Object source, Object mapper) {
    if (source instanceof Fallback) {
      Fallback fallback = (Fallback) source;
      fallback.stream = ((Stream) fallback.stream).mapToInt((ToIntFunction) mapper);
    } else {
      requireNonNull(mapper);
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void mapToLong(Object source, Object mapper) {
    if (source instanceof Fallback) {
      Fallback fallback = (Fallback) source;
      fallback.stream = ((Stream) fallback.stream).mapToLong((ToLongFunction) mapper);
    } else {
      requireNonNull(mapper);
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public static void mapToObj(Object source, Object mapper) {
    if (source instanceof Fallback) {
      Fallback fallback = (Fallback) source;
      fallback.stream = ((IntStream) fallback.stream).mapToObj((IntFunction) mapper);
    } else {
      requireNonNull(mapper);
    }
  }

  /**
   * Links a fused terminal to its site class, defined once in the caller's package and loader. Each
   * site has its own class, so the user's functions are called from per-site code with per-site
   * type profiles. The JVM may run a site's bootstrap on several threads at once; they all link to
   * the same class.
   */
  public static CallSite bootstrap(
      MethodHandles.Lookup caller, String name, MethodType type, int siteId) throws Throwable {
    Class<?> host = caller.lookupClass();
    LoaderSites sites = sitesFor(host.getClassLoader(), false);
    if (sites == null) {
      throw new IllegalStateException("No fused stream sites registered for " + host.getName());
    }
    Class<?> site;
    synchronized (sites.defineLock) {
      WeakReference<Class<?>> defined = sites.defined.get(siteId);
      site = defined == null ? null : defined.get();
      if (site == null) {
        byte[] bytes = sites.bytes.remove(siteId);
        String binaryName = sites.names.remove(siteId);
        if (bytes == null) {
          throw new IllegalStateException("No fused stream site registered for id " + siteId);
        }
        site = define(caller, binaryName, bytes);
        sites.defined.put(siteId, new WeakReference<Class<?>>(site));
      }
    }
    return new ConstantCallSite(caller.findStatic(site, "fuse", type));
  }

  private static Class<?> define(MethodHandles.Lookup caller, String binaryName, byte[] bytes)
      throws Throwable {
    if (LOOKUP_DEFINE != null) {
      return (Class<?>) LOOKUP_DEFINE.invoke(caller, bytes);
    }
    Class<?> host = caller.lookupClass();
    return (Class<?>)
        LOADER_DEFINE.invoke(
            host.getClassLoader(), binaryName, bytes, 0, bytes.length, host.getProtectionDomain());
  }
}
