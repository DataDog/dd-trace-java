package datadog.trace.agent.tooling.jit.stream.runtime;

import static java.util.Arrays.asList;
import static java.util.Objects.requireNonNull;

import datadog.trace.bootstrap.jit.StreamFusion;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;
import java.util.stream.BaseStream;
import java.util.stream.Collector;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Runtime support for fused stream pipelines, injected into each class loader before any of its
 * classes is rewritten to call it.
 *
 * <p>A rewritten pipeline calls {@link #source} where it used to call {@code stream()}, one hook
 * per intermediate operation at the operation's original position, and an {@code invokedynamic}
 * terminal linked by {@link #bootstrap}. Because this class is defined in the rewritten class's own
 * loader, and initialized as soon as it's injected, those calls always resolve.
 *
 * <p>Nothing here may throw a linkage error into application code:
 *
 * <ul>
 *   <li>{@link #bootstrap} never fails because of the generated site class. If that class can't be
 *       found or defined, it links {@link #replay} instead, which runs the original pipeline.
 *   <li>Calls into {@link StreamFusion} in agent-bootstrap are guarded: if it can't be reached,
 *       sources are treated as untrusted and sites are replayed.
 * </ul>
 *
 * <p>This class and its nested classes are injected as they are, so they use no lambdas, enums or
 * anonymous classes, which would compile to further classes.
 */
public final class FusedStreams {
  private FusedStreams() {}

  /** Names of every class that must be injected with this one. */
  public static final String[] CLASS_NAMES = {
    FusedStreams.class.getName(),
    FusedStreams.Fallback.class.getName(),
    FusedStreams.Headed.class.getName(),
    FusedStreams.Replay.class.getName()
  };

  /**
   * JDK collections whose {@code stream()} is {@code Collection.stream()} and whose own spliterator
   * binds late (or covers immutable data), so traversing it later is the same as traversing it at
   * {@code stream()}.
   */
  private static final Set<Class<?>> TRUSTED = new HashSet<>();

  /**
   * {@code Collections.unmodifiable*} wrappers whose {@code stream()} and {@code spliterator()}
   * both just delegate to the wrapped collection (JDK 8-25). {@code UnmodifiableEntrySet} wraps
   * each entry, so it is not listed.
   */
  private static final Set<Class<?>> WRAPPERS = new HashSet<>();

  /** Wrappers nest only when callers wrap wrappers on old JDKs; deeper chains just fall back. */
  private static final int MAX_WRAPPER_DEPTH = 4;

  /** {@code java.util.stream.ReferencePipeline$Head}: what {@code Collection.stream()} returns. */
  private static final Class<?> HEAD = jdkClass("java.util.stream.ReferencePipeline$Head");

  /**
   * {@code Lookup.defineClass(byte[])} on 9+: a normal class in the caller's package and loader.
   */
  private static final MethodHandle LOOKUP_DEFINE;

  /** Java 8 fallback: {@code ClassLoader.defineClass}, looked up once. */
  private static final Method LOADER_DEFINE;

  /** {@link #replay}, adapted to each site's type when its generated class can't be used. */
  private static final MethodHandle REPLAY;

  /** Site classes defined in this loader, by site id. They share this loader's lifetime. */
  private static final Map<Integer, Class<?>> DEFINED = new ConcurrentHashMap<>();

  private static final Object DEFINE_LOCK = new Object();

  /** False once a call into agent-bootstrap has failed to link; then it isn't tried again. */
  private static volatile boolean bootstrapReachable = true;

  /** Fault injection for tests: when set, no site class is defined, so every site is replayed. */
  static volatile boolean failDefinesForTesting;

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
      Class<?> type = jdkClass(name); // not present on every JDK
      if (type != null) {
        TRUSTED.add(type);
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
      Class<?> type = jdkClass(name); // the sequenced wrappers arrived in Java 21
      if (type != null) {
        WRAPPERS.add(type);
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

    try {
      REPLAY =
          MethodHandles.lookup()
              .findStatic(
                  FusedStreams.class,
                  "replay",
                  MethodType.methodType(Object.class, Replay.class, Object[].class));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e); // fails injection, so no class is rewritten
    }
  }

  /** Called right after injection, so this class is initialized before any rewritten code runs. */
  public static void initialize() {}

  private static Class<?> jdkClass(String name) {
    try {
      return Class.forName(name, false, null); // JDK class, no initialization
    } catch (ClassNotFoundException e) {
      return null;
    }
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
   * A site's pipeline, from its bootstrap argument {@code <C|S>|op,op,...|TERMINAL}: a collection
   * or {@code String.chars()} source, the intermediate operations' names, and the terminal.
   */
  static final class Replay {
    final boolean chars;
    final String[] ops;
    final String terminal;

    Replay(String shape) {
      int first = shape.indexOf('|');
      int last = shape.lastIndexOf('|');
      chars = shape.charAt(0) == 'S';
      List<String> names = new ArrayList<>();
      for (int start = first + 1; start < last; ) {
        int end = shape.indexOf(',', start);
        if (end < 0 || end > last) {
          end = last;
        }
        names.add(shape.substring(start, end));
        start = end + 1;
      }
      this.ops = names.toArray(new String[0]);
      terminal = shape.substring(last + 1);
    }
  }

  // Sources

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
   * True if no operation has been applied to the head, and it has been neither traversed nor
   * closed. A used head falls back, so its {@code IllegalStateException} comes from the first
   * operation, as in the original. False if that can't be read.
   */
  private static boolean isUnused(BaseStream<?, ?> head) {
    if (!bootstrapReachable) {
      return false;
    }
    try {
      return StreamFusion.linkedOrConsumed(head) == 0;
    } catch (LinkageError e) {
      bootstrapReachable = false;
      return false;
    } catch (Throwable e) {
      return false;
    }
  }

  /**
   * True if an unmodifiable wrapper (possibly nested) wraps a trusted collection. Its {@code
   * stream()} then streams the wrapped collection's own spliterator, which is the wrapper's {@code
   * spliterator()}, so fusing the wrapper traverses exactly what the original pipeline would.
   */
  private static boolean wrapsTrusted(Object wrapper) {
    if (!bootstrapReachable) {
      return false;
    }
    Object current = wrapper;
    for (int depth = 0; depth < MAX_WRAPPER_DEPTH; depth++) {
      Object inner;
      try {
        inner = StreamFusion.wrapped(current);
      } catch (LinkageError e) {
        bootstrapReachable = false;
        return false;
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

  // Linking

  /**
   * Links a fused terminal. Normally that's the class generated for the site, defined once in the
   * caller's package and loader, so the user's functions are called from per-site code with
   * per-site type profiles. If that class can't be found or defined, the site is linked to {@link
   * #replay} instead, which runs the original pipeline. The JVM may run a site's bootstrap on
   * several threads at once; they all link to the same class.
   */
  public static CallSite bootstrap(
      MethodHandles.Lookup caller, String name, MethodType type, int siteId, String shape) {
    try {
      Class<?> site = siteClass(caller, siteId);
      if (site != null) {
        return new ConstantCallSite(caller.findStatic(site, "fuse", type));
      }
    } catch (Throwable e) {
      // fall through to the replay below
    }
    recordFailedLink();
    return new ConstantCallSite(
        MethodHandles.insertArguments(REPLAY, 0, new Replay(shape))
            .asCollector(Object[].class, type.parameterCount())
            .asType(type));
  }

  private static Class<?> siteClass(MethodHandles.Lookup caller, int siteId) throws Throwable {
    synchronized (DEFINE_LOCK) {
      Class<?> site = DEFINED.get(siteId);
      if (site != null || failDefinesForTesting || !bootstrapReachable) {
        return site;
      }
      StreamFusion.Site registered;
      try {
        registered = StreamFusion.take(caller.lookupClass().getClassLoader(), siteId);
      } catch (LinkageError e) {
        bootstrapReachable = false;
        return null;
      }
      if (registered == null) {
        return null;
      }
      site = define(caller, registered.binaryName, registered.bytes);
      DEFINED.put(siteId, site);
      return site;
    }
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

  private static void recordFailedLink() {
    if (!bootstrapReachable) {
      return;
    }
    try {
      StreamFusion.recordFailedLink();
    } catch (LinkageError e) {
      bootstrapReachable = false;
    }
  }

  /** Number of site classes defined in this loader. */
  static int definedSites() {
    return DEFINED.size();
  }

  /**
   * Runs a site's original pipeline, for a site whose generated class couldn't be linked. {@code
   * args} are the fused call's arguments: the source, each operation's function, then the
   * terminal's arguments. The operations' null checks already ran at their original positions, and
   * a {@link Fallback} already has its operations applied, so this repeats exactly what the
   * original code does at the terminal.
   */
  @SuppressWarnings({"unchecked", "rawtypes"})
  static Object replay(Replay shape, Object[] args) {
    Object source = args[0];
    int arg = 1;
    BaseStream stream;
    if (source instanceof Fallback) {
      stream = ((Fallback) source).stream;
      arg += shape.ops.length;
    } else {
      stream = shape.chars ? ((String) source).chars() : stream(source);
      for (String op : shape.ops) {
        Object function = args[arg++];
        switch (op) {
          case "filter":
            stream = ((Stream) stream).filter((Predicate) function);
            break;
          case "map":
            stream = ((Stream) stream).map((Function) function);
            break;
          case "mapToInt":
            stream = ((Stream) stream).mapToInt((ToIntFunction) function);
            break;
          case "mapToLong":
            stream = ((Stream) stream).mapToLong((ToLongFunction) function);
            break;
          case "mapToObj":
            stream = ((IntStream) stream).mapToObj((IntFunction) function);
            break;
          default:
            throw new IllegalStateException("unknown operation " + op);
        }
      }
    }
    switch (shape.terminal) {
      case "TO_LIST":
      case "TO_SET":
      case "JOINING":
        return ((Stream) stream).collect((Collector) args[arg]);
      case "GROUPING_BY":
        return ((Stream) stream).collect(Collectors.groupingBy((Function) args[arg]));
      case "TO_MAP":
        return ((Stream) stream)
            .collect(Collectors.toMap((Function) args[arg], (Function) args[arg + 1]));
      case "ANY_MATCH":
        return ((Stream) stream).anyMatch((Predicate) args[arg]);
      case "ALL_MATCH":
        return ((Stream) stream).allMatch((Predicate) args[arg]);
      case "NONE_MATCH":
        return ((Stream) stream).noneMatch((Predicate) args[arg]);
      case "FIND_FIRST":
        return ((Stream) stream).findFirst();
      case "FIND_ANY":
        return ((Stream) stream).findAny();
      case "FOR_EACH":
        ((Stream) stream).forEach((Consumer) args[arg]);
        return null;
      case "SUM_INT":
        return ((IntStream) stream).sum();
      case "SUM_LONG":
        return ((LongStream) stream).sum();
      default:
        throw new IllegalStateException("unknown terminal " + shape.terminal);
    }
  }
}
