package datadog.config.processor;

import datadog.config.processor.Declarations.Declaration;
import java.util.ArrayList;
import java.util.List;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;

/** A checked config group: what the generated classes need. */
final class Group {
  private final TypeElement element;
  private final String packageName;
  private final String lifecycle;
  private final List<Binding> bindings;
  private final List<DerivedValue> derivedValues;

  /**
   * Creates a group.
   *
   * @param element the group class
   * @param packageName the package of the group
   * @param lifecycle the lifecycle of the group, {@code BUILD_TIME} or {@code RUNTIME}
   * @param bindings the keys and families of the group, in declaration order
   * @param derivedValues the derived values of the group, in declaration order
   */
  Group(
      TypeElement element,
      String packageName,
      String lifecycle,
      List<Binding> bindings,
      List<DerivedValue> derivedValues) {
    this.element = element;
    this.packageName = packageName;
    this.lifecycle = lifecycle;
    this.bindings = bindings;
    this.derivedValues = derivedValues;
  }

  /**
   * Returns the group class.
   *
   * @return the class annotated {@code @ConfigGroup}
   */
  TypeElement element() {
    return this.element;
  }

  /**
   * Returns the package of the group.
   *
   * @return the qualified package name
   */
  String packageName() {
    return this.packageName;
  }

  /**
   * Returns the lifecycle of the group.
   *
   * @return {@code BUILD_TIME} or {@code RUNTIME}
   */
  String lifecycle() {
    return this.lifecycle;
  }

  /**
   * Returns the keys and families of the group.
   *
   * @return the bindings, in declaration order
   */
  List<Binding> bindings() {
    return this.bindings;
  }

  /**
   * Returns the derived values of the group.
   *
   * @return the derived values, in declaration order
   */
  List<DerivedValue> derivedValues() {
    return this.derivedValues;
  }

  /**
   * Returns the simple name of the group.
   *
   * @return the simple name, such as {@code AIGuardConfig}
   */
  String name() {
    return this.element.getSimpleName().toString();
  }

  /**
   * Returns the keys of the group.
   *
   * @return the key bindings, in declaration order
   */
  List<Key> keys() {
    return bindings(Key.class);
  }

  /**
   * Returns the key families of the group.
   *
   * @return the family bindings, in declaration order
   */
  List<Family> families() {
    return bindings(Family.class);
  }

  private <T extends Binding> List<T> bindings(Class<T> type) {
    List<T> bindings = new ArrayList<>();
    for (Binding binding : this.bindings) {
      if (type.isInstance(binding)) {
        bindings.add(type.cast(binding));
      }
    }
    return bindings;
  }

  /** An abstract accessor bound to a key or a key family: a {@link Key} or a {@link Family}. */
  interface Binding {
    /**
     * Returns the accessor.
     *
     * @return the abstract method
     */
    ExecutableElement method();

    /**
     * Returns the lifecycle of the binding.
     *
     * @return its own lifecycle, else the lifecycle of the group
     */
    String lifecycle();

    /**
     * Returns the name of the accessor.
     *
     * @return the method name
     */
    default String name() {
      return method().getSimpleName().toString();
    }
  }

  /** An accessor bound to a key. */
  static final class Key implements Binding {
    private final ExecutableElement method;
    private final Declaration declaration;
    private final ValueType type;
    private final String lifecycle;
    private final String resolution;
    private final String nullable;
    private final String defaultMethod;

    /**
     * Creates a key binding.
     *
     * @param method the accessor
     * @param declaration the declaration of the key
     * @param type the type the key converts to
     * @param lifecycle the lifecycle of the binding
     * @param resolution the resolution mode, such as {@code FIRST}
     * @param nullable the qualified name of the {@code Nullable} annotation of the accessor, or
     *     {@code null} if it has none
     * @param defaultMethod the name of the static method of the group that gives the default, or
     *     {@code null} for the declared default
     */
    Key(
        ExecutableElement method,
        Declaration declaration,
        ValueType type,
        String lifecycle,
        String resolution,
        String nullable,
        String defaultMethod) {
      this.method = method;
      this.declaration = declaration;
      this.type = type;
      this.lifecycle = lifecycle;
      this.resolution = resolution;
      this.nullable = nullable;
      this.defaultMethod = defaultMethod;
    }

    @Override
    public ExecutableElement method() {
      return this.method;
    }

    /**
     * Returns the declaration of the key.
     *
     * @return the declaration
     */
    Declaration declaration() {
      return this.declaration;
    }

    /**
     * Returns the type the key converts to.
     *
     * @return the value type
     */
    ValueType type() {
      return this.type;
    }

    @Override
    public String lifecycle() {
      return this.lifecycle;
    }

    /**
     * Returns the resolution mode of the key.
     *
     * @return the resolution mode, such as {@code FIRST}
     */
    String resolution() {
      return this.resolution;
    }

    /**
     * Returns the {@code Nullable} annotation of the accessor.
     *
     * @return its qualified name, or {@code null} if the accessor has none
     */
    String nullable() {
      return this.nullable;
    }

    /**
     * Returns the static method of the group that gives the default of the key.
     *
     * @return its name, or {@code null} for the declared default
     */
    String defaultMethod() {
      return this.defaultMethod;
    }
  }

  /** An accessor bound to a key family. */
  static final class Family implements Binding {
    private final ExecutableElement method;
    private final String pattern;
    private final ValueType type;
    private final String lifecycle;
    private final List<Declaration> members;

    /**
     * Creates a family binding.
     *
     * @param method the accessor
     * @param pattern the pattern of the key names, such as {@code DD_TRACE_{name}_ENABLED}
     * @param type the type the keys convert to
     * @param lifecycle the lifecycle of the binding
     * @param members the declared keys of the family
     */
    Family(
        ExecutableElement method,
        String pattern,
        ValueType type,
        String lifecycle,
        List<Declaration> members) {
      this.method = method;
      this.pattern = pattern;
      this.type = type;
      this.lifecycle = lifecycle;
      this.members = members;
    }

    @Override
    public ExecutableElement method() {
      return this.method;
    }

    /**
     * Returns the pattern of the key names.
     *
     * @return the pattern, such as {@code DD_TRACE_{name}_ENABLED}
     */
    String pattern() {
      return this.pattern;
    }

    /**
     * Returns the type the keys convert to.
     *
     * @return the value type
     */
    ValueType type() {
      return this.type;
    }

    @Override
    public String lifecycle() {
      return this.lifecycle;
    }

    /**
     * Returns the declared keys of the family.
     *
     * @return the member declarations, in file order
     */
    List<Declaration> members() {
      return this.members;
    }
  }

  /** A method computing a derived value. */
  static final class DerivedValue {
    private final ExecutableElement method;
    private final String nullable;

    /**
     * Creates a derived value.
     *
     * @param method the method
     * @param nullable the qualified name of its {@code Nullable} annotation, or {@code null}
     */
    DerivedValue(ExecutableElement method, String nullable) {
      this.method = method;
      this.nullable = nullable;
    }

    /**
     * Returns the method computing the value.
     *
     * @return the method
     */
    ExecutableElement method() {
      return this.method;
    }

    /**
     * Returns the {@code Nullable} annotation of the method.
     *
     * @return its qualified name, or {@code null} if the method has none
     */
    String nullable() {
      return this.nullable;
    }

    /**
     * Returns the name of the method.
     *
     * @return the method name
     */
    String name() {
      return this.method.getSimpleName().toString();
    }
  }
}
