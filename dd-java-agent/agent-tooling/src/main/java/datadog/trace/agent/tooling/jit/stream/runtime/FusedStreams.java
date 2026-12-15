package datadog.trace.agent.tooling.jit.stream.runtime;

import static java.util.Arrays.asList;
import static java.util.Objects.requireNonNull;

import datadog.trace.bootstrap.jit.StreamFusion;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.Set;
import java.util.Spliterator;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;
import java.util.stream.BaseStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Runtime support for fused stream pipelines, injected into each class loader before any of its
 * classes is rewritten to call it.
 *
 * <p>A rewritten pipeline calls {@link #source} where it used to call {@code stream()}, one hook
 * per intermediate operation at the operation's original position, and a static call into the class
 * generated for its site at the terminal. This class and every site class are defined in the
 * rewritten class's own loader, and initialized, before the rewrite is used, so those calls always
 * resolve: a failed link would be cached for the call site, so nothing is left to fail later.
 *
 * <p>Calls into {@link StreamFusion} in agent-bootstrap are guarded: if it can't be reached,
 * sources are treated as untrusted and pipelines run as they originally would.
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
    FusedStreams.Headed.class.getName()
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

  /** False once a call into agent-bootstrap has failed to link; then it isn't tried again. */
  private static volatile boolean bootstrapReachable = true;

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
}
