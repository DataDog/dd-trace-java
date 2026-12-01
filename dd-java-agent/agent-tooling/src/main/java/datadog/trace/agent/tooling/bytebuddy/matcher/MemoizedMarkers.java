package datadog.trace.agent.tooling.bytebuddy.matcher;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Map;
import net.bytebuddy.description.NamedElement;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Finds, at build time, matchers that are memoized at runtime: every matcher created through {@link
 * HierarchyMatchers} is. A memoized matcher reads per-type results that may have been computed
 * before it existed, so a module that creates one after installation (by loading lazily) could see
 * stale results. The index keeps such modules eager.
 *
 * <p>{@link #supplier()} is registered while the index is generated: its matchers behave like
 * {@link HierarchyMatchers#simpleChecks()} and are marked, so {@link #containsMemoized} can find
 * them inside any matcher, including ones modules cache in static fields.
 */
public final class MemoizedMarkers {
  private MemoizedMarkers() {}

  /** A matcher that will be memoized at runtime. */
  static final class Marked<T> extends ElementMatcher.Junction.ForNonNullValues<T> {
    private final ElementMatcher<? super T> delegate;
    // inherited through supertypes whose names aren't known (e.g. hasSuperMethod)
    final boolean inheritedFromUnnamed;

    Marked(ElementMatcher<? super T> delegate) {
      this(delegate, false);
    }

    Marked(ElementMatcher<? super T> delegate, boolean inheritedFromUnnamed) {
      this.delegate = delegate;
      this.inheritedFromUnnamed = inheritedFromUnnamed;
    }

    @Override
    protected boolean doMatch(T target) {
      return delegate.matches(target);
    }
  }

  public static HierarchyMatchers.Supplier supplier() {
    HierarchyMatchers.Supplier simple = HierarchyMatchers.simpleChecks();
    return new HierarchyMatchers.Supplier() {
      @Override
      public ElementMatcher.Junction<TypeDescription> declaresAnnotation(
          ElementMatcher<? super NamedElement> matcher) {
        return new Marked<>(simple.declaresAnnotation(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresField(
          ElementMatcher<? super FieldDescription> matcher) {
        return new Marked<>(simple.declaresField(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresMethod(
          ElementMatcher<? super MethodDescription> matcher) {
        return new Marked<>(simple.declaresMethod(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> concreteClass() {
        return new Marked<>(simple.concreteClass());
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> extendsClass(
          ElementMatcher<? super TypeDescription> matcher) {
        return new Marked<>(simple.extendsClass(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> implementsInterface(
          ElementMatcher<? super TypeDescription> matcher) {
        return new Marked<>(simple.implementsInterface(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> hasInterface(
          ElementMatcher<? super TypeDescription> matcher) {
        return new Marked<>(simple.hasInterface(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> hasSuperType(
          ElementMatcher<? super TypeDescription> matcher) {
        return new Marked<>(simple.hasSuperType(matcher));
      }

      @Override
      public ElementMatcher.Junction<MethodDescription> hasSuperMethod(
          ElementMatcher<? super MethodDescription> matcher) {
        return new Marked<>(simple.hasSuperMethod(matcher), true);
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresContextField(
          String keyClassName, String contextClassName) {
        return new Marked<>(simple.declaresContextField(keyClassName, contextClassName));
      }
    };
  }

  /**
   * Whether {@code matcher} holds a matcher that is memoized at runtime: one marked by {@link
   * #supplier()}, or one of the memoizer's own. Walks the object graph reachable from it (fields,
   * arrays and collections), so it finds them in any combinator.
   */
  public static boolean containsMemoized(Object matcher) {
    return contains(matcher, new IdentityHashMap<>(), 0);
  }

  private static boolean contains(Object node, Map<Object, Boolean> seen, int depth) {
    if (null == node || depth > 32 || seen.put(node, Boolean.TRUE) != null) {
      return false;
    }
    if (node instanceof Marked || isMemoizerMatcher(node.getClass())) {
      return true;
    }
    Class<?> type = node.getClass();
    if (type.isArray()) {
      if (type.getComponentType().isPrimitive()) {
        return false;
      }
      for (int i = 0, n = Array.getLength(node); i < n; i++) {
        if (contains(Array.get(node, i), seen, depth + 1)) {
          return true;
        }
      }
      return false;
    }
    if (node instanceof Collection) {
      for (Object element : (Collection<?>) node) {
        if (contains(element, seen, depth + 1)) {
          return true;
        }
      }
      return false;
    }
    if (!worthWalking(type)) {
      return false;
    }
    for (Class<?> c = type; null != c && c != Object.class; c = c.getSuperclass()) {
      for (Field field : c.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
          continue;
        }
        try {
          field.setAccessible(true);
          if (contains(field.get(node), seen, depth + 1)) {
            return true;
          }
        } catch (Throwable ignored) {
          // can't look inside; nothing marked we can find there
        }
      }
    }
    return false;
  }

  /** Matchers and lambdas from our code or ByteBuddy's; not strings, types or JDK values. */
  private static boolean worthWalking(Class<?> type) {
    String name = type.getName();
    return name.startsWith("datadog.") || name.startsWith("net.bytebuddy.matcher.");
  }

  private static boolean isMemoizerMatcher(Class<?> type) {
    return type.getName().startsWith("datadog.trace.agent.tooling.bytebuddy.memoize.");
  }
}
