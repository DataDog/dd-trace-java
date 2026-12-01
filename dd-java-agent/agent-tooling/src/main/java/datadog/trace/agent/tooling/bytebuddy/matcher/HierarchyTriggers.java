package datadog.trace.agent.tooling.bytebuddy.matcher;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.bytebuddy.description.NamedElement;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Finds, at build time, the supertype names a hierarchy matcher requires: a type it matches must
 * have one of those names in its hierarchy, itself included. Such a matcher can't match any type
 * whose hierarchy has been walked without meeting one of the names, which is what lets a module be
 * loaded the first time one of its names is met.
 *
 * <p>Works on matchers built through {@link #recordingSupplier()}, which records each supertype
 * check it hands out, and on ByteBuddy's {@code and}/{@code or} combinations of them. Anything else
 * is unknown, so it requires nothing.
 */
public final class HierarchyTriggers {
  private HierarchyTriggers() {}

  /**
   * A supplier for index generation: its matchers behave like {@link
   * HierarchyMatchers#simpleChecks()}, and its supertype checks also record the names they require.
   */
  public static HierarchyMatchers.Supplier recordingSupplier() {
    HierarchyMatchers.Supplier simple = HierarchyMatchers.simpleChecks();
    return new HierarchyMatchers.Supplier() {
      @Override
      public ElementMatcher.Junction<TypeDescription> declaresAnnotation(
          ElementMatcher<? super NamedElement> matcher) {
        return simple.declaresAnnotation(matcher);
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresField(
          ElementMatcher<? super FieldDescription> matcher) {
        return simple.declaresField(matcher);
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresMethod(
          ElementMatcher<? super MethodDescription> matcher) {
        return simple.declaresMethod(matcher);
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> concreteClass() {
        return simple.concreteClass();
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> extendsClass(
          ElementMatcher<? super TypeDescription> matcher) {
        return new RequiresSupertype(simple.extendsClass(matcher), names(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> implementsInterface(
          ElementMatcher<? super TypeDescription> matcher) {
        return new RequiresSupertype(simple.implementsInterface(matcher), names(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> hasInterface(
          ElementMatcher<? super TypeDescription> matcher) {
        return new RequiresSupertype(simple.hasInterface(matcher), names(matcher));
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> hasSuperType(
          ElementMatcher<? super TypeDescription> matcher) {
        return new RequiresSupertype(simple.hasSuperType(matcher), names(matcher));
      }

      @Override
      public ElementMatcher.Junction<MethodDescription> hasSuperMethod(
          ElementMatcher<? super MethodDescription> matcher) {
        return simple.hasSuperMethod(matcher);
      }

      @Override
      public ElementMatcher.Junction<TypeDescription> declaresContextField(
          String keyClassName, String contextClassName) {
        return simple.declaresContextField(keyClassName, contextClassName);
      }
    };
  }

  /** The exact names a name matcher accepts; {@code null} if it isn't an exact-name matcher. */
  @Nullable
  private static Set<String> names(ElementMatcher<?> matcher) {
    if (matcher instanceof NameMatchers.Named) {
      Set<String> names = new LinkedHashSet<>();
      names.add(((NameMatchers.Named<?>) matcher).name);
      return names;
    } else if (matcher instanceof NameMatchers.OneOf) {
      return new LinkedHashSet<>(((NameMatchers.OneOf<?>) matcher).names);
    }
    return null;
  }

  /**
   * The names one of which must be in the hierarchy of any type {@code matcher} matches; {@code
   * null} if that isn't known.
   */
  @Nullable
  public static Set<String> requiredSupertypes(ElementMatcher<?> matcher) {
    if (matcher instanceof RequiresSupertype) {
      return ((RequiresSupertype) matcher).names;
    } else if (matcher instanceof NameMatchers.Named || matcher instanceof NameMatchers.OneOf) {
      return names(matcher); // the type's own name, which is in its hierarchy
    } else if (matcher instanceof ElementMatcher.Junction.Conjunction) {
      // any one requirement is enough: take the smallest
      Set<String> best = null;
      for (ElementMatcher<?> child : children(matcher)) {
        Set<String> required = requiredSupertypes(child);
        if (null != required && (null == best || required.size() < best.size())) {
          best = required;
        }
      }
      return best;
    } else if (matcher instanceof ElementMatcher.Junction.Disjunction) {
      // every alternative must require a name
      Set<String> union = new LinkedHashSet<>();
      for (ElementMatcher<?> child : children(matcher)) {
        Set<String> required = requiredSupertypes(child);
        if (null == required) {
          return null;
        }
        union.addAll(required);
      }
      return union;
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static Collection<ElementMatcher<?>> children(ElementMatcher<?> junction) {
    try {
      Field field = junction.getClass().getDeclaredField("matchers");
      field.setAccessible(true);
      return (List<ElementMatcher<?>>) field.get(junction);
    } catch (ReflectiveOperationException | RuntimeException e) {
      throw new IllegalStateException("Can't read the parts of " + junction, e);
    }
  }

  /** A supertype check that records the exact names it requires ({@code null} if not exact). */
  static final class RequiresSupertype
      extends ElementMatcher.Junction.ForNonNullValues<TypeDescription> {
    private final ElementMatcher<TypeDescription> delegate;
    @Nullable final Set<String> names;

    RequiresSupertype(ElementMatcher<TypeDescription> delegate, @Nullable Set<String> names) {
      this.delegate = delegate;
      this.names = names;
    }

    @Override
    protected boolean doMatch(TypeDescription target) {
      return delegate.matches(target);
    }
  }
}
