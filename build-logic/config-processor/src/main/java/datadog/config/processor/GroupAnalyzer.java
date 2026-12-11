package datadog.config.processor;

import static datadog.config.processor.Names.CONFIG_GROUP;
import static datadog.config.processor.Names.CONFIG_GROUP_KEY;
import static datadog.config.processor.Names.CONFIG_KEY;
import static datadog.config.processor.Names.CONFIG_KEY_FAMILY;
import static datadog.config.processor.Names.DERIVED;
import static datadog.config.processor.Names.KEY_FAMILY;
import static datadog.config.processor.Names.VALUE_PARSER;
import static datadog.config.processor.Names.isType;
import static datadog.config.processor.Names.keyField;
import static java.util.Arrays.asList;
import static java.util.Collections.unmodifiableSet;
import static javax.lang.model.element.ElementKind.CLASS;
import static javax.lang.model.element.Modifier.ABSTRACT;
import static javax.lang.model.element.Modifier.FINAL;
import static javax.lang.model.element.Modifier.PRIVATE;
import static javax.lang.model.element.Modifier.PUBLIC;
import static javax.lang.model.element.Modifier.STATIC;
import static javax.lang.model.element.NestingKind.MEMBER;
import static javax.lang.model.element.NestingKind.TOP_LEVEL;
import static javax.lang.model.type.TypeKind.DECLARED;
import static javax.lang.model.type.TypeKind.VOID;
import static javax.lang.model.util.ElementFilter.constructorsIn;
import static javax.lang.model.util.ElementFilter.fieldsIn;
import static javax.lang.model.util.ElementFilter.methodsIn;
import static javax.tools.Diagnostic.Kind.ERROR;

import datadog.config.processor.Declarations.Declaration;
import datadog.config.processor.Group.Binding;
import datadog.config.processor.Group.DerivedValue;
import datadog.config.processor.Group.Family;
import datadog.config.processor.Group.Key;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import javax.annotation.processing.Messager;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * Checks config groups against the declaration file and the rules that generated code needs: each
 * key is declared, not deprecated and bound once, to a type that accepts its declared type and
 * default; generated classes can extend the group, override its accessors and derived methods, and
 * create its parsers. Then builds their model. Errors name the key, the accessor and what to
 * change.
 */
final class GroupAnalyzer {
  private static final Set<String> OBJECT_METHODS =
      unmodifiableSet(
          new HashSet<>(
              asList(
                  "clone",
                  "equals",
                  "finalize",
                  "getClass",
                  "hashCode",
                  "notify",
                  "notifyAll",
                  "toString",
                  "wait")));
  private static final String NAME = "{name}";

  private final Elements elements;
  private final Types types;
  private final Messager messager;
  private final Declarations declarations;
  private boolean failed;

  /**
   * Creates an analyzer for one compilation.
   *
   * @param elements the element utilities
   * @param types the type utilities
   * @param messager where to report errors
   * @param declarations the declared keys
   */
  GroupAnalyzer(Elements elements, Types types, Messager messager, Declarations declarations) {
    this.elements = elements;
    this.types = types;
    this.messager = messager;
    this.declarations = declarations;
  }

  /**
   * Checks a group and builds its model. It only reads the group, so the processor is isolating:
   * {@code Config} reports a key bound with two lifecycles when both bindings are read.
   *
   * @param group the class annotated {@code @ConfigGroup}
   * @return the model, or {@code null} if the group has errors, which are reported
   */
  Group analyze(TypeElement group) {
    this.failed = false;
    String name = group.getSimpleName().toString();
    if (group.getKind() != CLASS
        || group.getNestingKind() != TOP_LEVEL
        || !group.getModifiers().contains(ABSTRACT)) {
      error(group, "@ConfigGroup applies to top-level abstract classes; make %s one.", name);
      return null;
    }
    if (this.elements.getPackageOf(group).isUnnamed()) {
      error(group, "%s must be in a named package: generated code imports from it.", name);
    }
    if (!group.getTypeParameters().isEmpty()) {
      error(group, "%s cannot have type parameters: groups are created from a Config.", name);
    }
    checkConstructor(group);
    checkKey(group);
    String lifecycle = enumValue(annotation(group, CONFIG_GROUP), "lifecycle");
    List<Binding> bindings = new ArrayList<>();
    List<DerivedValue> derivedValues = new ArrayList<>();
    Map<String, ExecutableElement> bound = new LinkedHashMap<>();
    for (ExecutableElement method : methodsIn(group.getEnclosedElements())) {
      AnnotationMirror key = annotation(method, CONFIG_KEY);
      AnnotationMirror family = annotation(method, CONFIG_KEY_FAMILY);
      AnnotationMirror derived = annotation(method, DERIVED);
      boolean isAbstract = method.getModifiers().contains(ABSTRACT);
      String methodName = method.getSimpleName().toString();
      if ((key != null || family != null || derived != null || isAbstract)
          && OBJECT_METHODS.contains(methodName)) {
        error(method, "%s() is an Object method and cannot be an accessor.", methodName);
      } else if ((key != null ? 1 : 0) + (family != null ? 1 : 0) + (derived != null ? 1 : 0) > 1) {
        error(
            method,
            "%s() can only have one of @ConfigKey, @ConfigKeyFamily and @Derived.",
            methodName);
      } else if (key != null) {
        Key binding = key(group, method, key, lifecycle, bound);
        if (binding != null) {
          bindings.add(binding);
        }
      } else if (family != null) {
        Family binding = family(method, family, lifecycle);
        if (binding != null) {
          bindings.add(binding);
        }
      } else if (derived != null) {
        DerivedValue value = derived(method);
        if (value != null) {
          derivedValues.add(value);
        }
      } else if (isAbstract) {
        error(
            method,
            "%s() is abstract but is neither a @ConfigKey nor a @ConfigKeyFamily; bind it to a key"
                + " or give it a body.",
            methodName);
      }
    }
    for (ExecutableElement method : methodsIn(this.elements.getAllMembers(group))) {
      if (method.getModifiers().contains(ABSTRACT) && !method.getEnclosingElement().equals(group)) {
        error(
            group,
            "%s inherits the abstract method %s() from %s; redeclare it with @ConfigKey or"
                + " @ConfigKeyFamily, or implement it.",
            name,
            method.getSimpleName(),
            method.getEnclosingElement().getSimpleName());
      }
    }
    if (this.failed) {
      return null;
    }
    String packageName = this.elements.getPackageOf(group).getQualifiedName().toString();
    return new Group(group, packageName, lifecycle, bindings, derivedValues);
  }

  /**
   * Reports a binding annotation on a method of a class that is not a config group.
   *
   * @param method the annotated method
   * @param annotation the simple name of the annotation
   */
  void checkEnclosed(ExecutableElement method, String annotation) {
    TypeElement type = (TypeElement) method.getEnclosingElement();
    if (annotation(type, CONFIG_GROUP) == null) {
      error(
          method,
          "@%s must be on a method of a @ConfigGroup class; annotate %s with @ConfigGroup.",
          annotation,
          type.getSimpleName());
    }
  }

  private Key key(
      TypeElement group,
      ExecutableElement method,
      AnnotationMirror annotation,
      String groupLifecycle,
      Map<String, ExecutableElement> bound) {
    if (!checkAccessor(method, "@ConfigKey")) {
      return null;
    }
    String accessor = method.getSimpleName() + "()";
    AnnotationValue nameValue = value(annotation, "value");
    String name = (String) nameValue.getValue();
    String lifecycle = lifecycle(method, annotation, groupLifecycle);
    Declaration declaration = this.declarations.get(name);
    if (declaration == null) {
      error(
          method,
          annotation,
          nameValue,
          "%s is not declared in %s. Declare it there, or fix the name.",
          name,
          this.declarations.file());
      return null;
    }
    String replacement = this.declarations.replacement(name);
    if (replacement != null) {
      error(
          method,
          annotation,
          nameValue,
          "%s is deprecated in %s; bind %s instead.",
          name,
          this.declarations.file(),
          replacement);
      return null;
    }
    ExecutableElement previous = bound.putIfAbsent(name, method);
    if (previous != null) {
      error(
          method,
          annotation,
          nameValue,
          "%s is already bound to %s() in %s; bind each key once and read that accessor.",
          name,
          previous.getSimpleName(),
          group.getSimpleName());
      return null;
    }
    if (!ValueType.supported(declaration.type())) {
      error(
          method,
          "%s has the declared type %s, which config groups do not support.",
          name,
          declaration.type());
      return null;
    }
    TypeMirror returnType = method.getReturnType();
    ValueType type = valueType(group, method, annotation, declaration, returnType);
    if (type == null) {
      return null;
    }
    String nullable = nullable(method);
    checkNullable(method, nullable);
    AnnotationValue defaultMethodValue = value(annotation, "defaultMethod");
    String defaultMethod = (String) defaultMethodValue.getValue();
    if (defaultMethod.isEmpty()) {
      defaultMethod = null;
    } else {
      TypeMirror defaultType =
          type.kind() == ValueType.Kind.PARSED
              ? parsedType((TypeMirror) value(annotation, "parser").getValue())
              : returnType;
      checkDefaultMethod(group, method, annotation, defaultMethodValue, defaultType);
    }
    String defaultValue = declaration.defaultValue();
    if (defaultValue == null && defaultMethod == null && nullable == null) {
      if (returnType.getKind().isPrimitive()) {
        error(
            method,
            "%s has no default; return a @Nullable %s from %s, or compute a default in a @Derived"
                + " method.",
            name,
            simple(boxed(returnType)),
            accessor);
      } else {
        error(
            method,
            "%s has no default; annotate %s with @Nullable, or compute a default in a @Derived"
                + " method.",
            name,
            accessor);
      }
    }
    if (defaultValue != null && defaultMethod == null && !type.converts(defaultValue)) {
      error(
          method,
          "%s declares the default \"%s\", which does not convert to %s; fix the declaration in %s"
              + " or the return type of %s.",
          name,
          defaultValue,
          simple(returnType),
          this.declarations.file(),
          accessor);
    }
    String resolution = enumValue(annotation, "resolution");
    if (resolution.equals("MERGE") && type.kind() != ValueType.Kind.MAP) {
      error(
          method,
          "%s uses MERGE resolution, which needs a Map<String, String> accessor, not %s.",
          name,
          simple(returnType));
    }
    return new Key(method, declaration, type, lifecycle, resolution, nullable, defaultMethod);
  }

  /**
   * Checks the {@code defaultMethod} of a key: a static method of the group that the generated
   * descriptor, in the package of the group, can call without argument and without handling a
   * checked exception, and that returns the type of the values of the key.
   */
  private void checkDefaultMethod(
      TypeElement group,
      ExecutableElement accessor,
      AnnotationMirror annotation,
      AnnotationValue value,
      TypeMirror type) {
    String name = (String) value.getValue();
    ExecutableElement method = null;
    for (ExecutableElement candidate : methodsIn(this.elements.getAllMembers(group))) {
      if (candidate.getSimpleName().contentEquals(name)
          && (method == null || candidate.getParameters().isEmpty())) {
        method = candidate;
      }
    }
    if (method == null) {
      error(
          accessor,
          annotation,
          value,
          "%s has no method %s(); declare it as a static method that returns %s.",
          group.getSimpleName(),
          name,
          simple(type));
      return;
    }
    String what = "defaultMethod " + name + "()";
    Set<Modifier> modifiers = method.getModifiers();
    if (!modifiers.contains(STATIC)) {
      error(
          accessor,
          "%s must be static: the generated descriptor calls it without an instance.",
          what);
      return;
    }
    if (!checkNoParameters(accessor, method, "defaultMethod")) {
      return;
    }
    if (!this.types.isSameType(method.getReturnType(), type)) {
      error(
          accessor,
          "%s must return %s, the type of the values of %s(), not %s.",
          what,
          simple(type),
          accessor.getSimpleName(),
          simple(method.getReturnType()));
      return;
    }
    PackageElement groupPackage = this.elements.getPackageOf(group);
    if (modifiers.contains(PRIVATE)
        || (!modifiers.contains(PUBLIC)
            && !this.elements.getPackageOf(method).equals(groupPackage))) {
      error(
          accessor,
          "%s is not accessible from %s, where the generated descriptor calls it; make it %s.",
          what,
          groupPackage.getQualifiedName(),
          modifiers.contains(PRIVATE) ? "package-private" : "public");
      return;
    }
    checkUnchecked(accessor, method, what, "the generated descriptor calls it");
  }

  private ValueType valueType(
      TypeElement group,
      ExecutableElement method,
      AnnotationMirror annotation,
      Declaration declaration,
      TypeMirror returnType) {
    String name = declaration.name();
    String accessor = method.getSimpleName() + "()";
    TypeMirror parser = (TypeMirror) value(annotation, "parser").getValue();
    TypeElement parserElement = (TypeElement) this.types.asElement(parser);
    if (parserElement.getQualifiedName().contentEquals(VALUE_PARSER)) {
      ValueType type = ValueType.of(returnType);
      if (type == null || !type.accepts(declaration.type())) {
        error(
            method,
            "%s is declared as %s and cannot bind to %s. Return %s.",
            name,
            declaration.type(),
            simple(returnType),
            ValueType.accepted(declaration.type()));
        return null;
      }
      return type;
    }
    if (!ValueType.parsable(declaration.type())) {
      error(
          method,
          "%s is declared as %s, which a ValueParser cannot parse; remove the parser and return %s.",
          name,
          declaration.type(),
          ValueType.accepted(declaration.type()));
      return null;
    }
    ExecutableElement constructor = publicNoArgConstructor(parserElement);
    if (parserElement.getKind() != CLASS
        || parserElement.getModifiers().contains(ABSTRACT)
        || constructor == null) {
      error(
          method,
          "%s must be a class with a public constructor without parameter.",
          parserElement.getSimpleName());
      return null;
    }
    if (!checkReachable(method, parserElement, this.elements.getPackageOf(group))
        || !checkUnchecked(
            method,
            constructor,
            parserElement.getSimpleName() + "()",
            "the generated descriptor creates it")) {
      return null;
    }
    TypeMirror parsedType = parsedType(parser);
    if (parsedType == null) {
      error(
          method,
          "%s must implement ValueParser with a type argument.",
          parserElement.getSimpleName());
      return null;
    }
    if (!this.types.isAssignable(parsedType, returnType)) {
      error(
          method,
          "%s parses %s values, which %s cannot return.",
          parserElement.getSimpleName(),
          simple(parsedType),
          accessor);
      return null;
    }
    return ValueType.parsed(parserElement, parsedType, declaration.type());
  }

  /**
   * Checks that the generated descriptor, in the package of the group, can create a parser: the
   * parser and its enclosing classes are accessible from there, and a nested parser is static.
   */
  private boolean checkReachable(
      ExecutableElement method, TypeElement parser, PackageElement groupPackage) {
    for (Element type = parser; type instanceof TypeElement; type = type.getEnclosingElement()) {
      Set<Modifier> modifiers = type.getModifiers();
      if (modifiers.contains(PRIVATE)
          || (!modifiers.contains(PUBLIC)
              && !this.elements.getPackageOf(type).equals(groupPackage))) {
        error(
            method,
            "%s is not accessible from %s, where the generated descriptor creates %s; make it"
                + " public.",
            type.getSimpleName(),
            groupPackage.getQualifiedName(),
            parser.getSimpleName());
        return false;
      }
    }
    if (parser.getNestingKind() == MEMBER && !parser.getModifiers().contains(STATIC)) {
      error(
          method,
          "%s must be static: the generated descriptor creates it without an enclosing instance.",
          parser.getSimpleName());
      return false;
    }
    return true;
  }

  private Family family(
      ExecutableElement method, AnnotationMirror annotation, String groupLifecycle) {
    if (!checkAccessor(method, "@ConfigKeyFamily")) {
      return null;
    }
    String accessor = method.getSimpleName() + "()";
    AnnotationValue patternValue = value(annotation, "value");
    String pattern = (String) patternValue.getValue();
    String lifecycle = lifecycle(method, annotation, groupLifecycle);
    int start = pattern.indexOf(NAME);
    if (start < 0 || start != pattern.lastIndexOf(NAME)) {
      error(
          method,
          annotation,
          patternValue,
          "%s must hold %s exactly once, where the name of a member goes.",
          pattern,
          NAME);
      return null;
    }
    TypeMirror returnType = method.getReturnType();
    TypeMirror valueType = null;
    if (isType(returnType, KEY_FAMILY)) {
      List<? extends TypeMirror> arguments = ((DeclaredType) returnType).getTypeArguments();
      if (arguments.size() == 1) {
        valueType = arguments.get(0);
      }
    }
    if (valueType == null) {
      error(method, "%s must return KeyFamily<T>, with T the type of its keys.", accessor);
      return null;
    }
    ValueType type = ValueType.of(valueType);
    if (type == null || valueType.getKind() != DECLARED) {
      error(
          method,
          "KeyFamily<%s> is not supported; use %s.",
          simple(valueType),
          ValueType.familyTypes());
      return null;
    }
    String prefix = pattern.substring(0, start);
    String suffix = pattern.substring(start + NAME.length());
    List<Declaration> members = new ArrayList<>();
    for (Declaration declaration : this.declarations.all()) {
      String key = declaration.name();
      if (key.length() > prefix.length() + suffix.length()
          && key.startsWith(prefix)
          && key.endsWith(suffix)
          && type.accepts(declaration.type())) {
        members.add(declaration);
      }
    }
    if (members.isEmpty()) {
      error(
          method,
          annotation,
          patternValue,
          "%s matches no declared %s key; fix the pattern or declare its keys in %s.",
          pattern,
          type.kind().declaredType(),
          this.declarations.file());
      return null;
    }
    return new Family(method, pattern, type, lifecycle, members);
  }

  private DerivedValue derived(ExecutableElement method) {
    String accessor = method.getSimpleName() + "()";
    for (Modifier modifier : asList(PRIVATE, FINAL, STATIC, ABSTRACT)) {
      if (method.getModifiers().contains(modifier)) {
        error(
            method,
            "@Derived %s must not be %s: the generated classes override it to compute it once.",
            accessor,
            modifier);
        return null;
      }
    }
    if (!checkNoParameters(method, "@Derived")) {
      return null;
    }
    if (method.getReturnType().getKind() == VOID) {
      error(method, "@Derived %s must return a value.", accessor);
      return null;
    }
    if (!checkUnchecked(
        method,
        method,
        "@Derived " + accessor,
        "the generated classes override it without a throws clause")) {
      return null;
    }
    String nullable = nullable(method);
    if (!checkNullable(method, nullable)) {
      return null;
    }
    return new DerivedValue(method, nullable);
  }

  /** Checks that a method returns a reference type if it is annotated {@code @Nullable}. */
  private boolean checkNullable(ExecutableElement method, String nullable) {
    TypeMirror returnType = method.getReturnType();
    if (nullable != null && returnType.getKind().isPrimitive()) {
      error(
          method,
          "%s() returns the primitive %s, which cannot be null; return %s to annotate it"
              + " @Nullable.",
          method.getSimpleName(),
          returnType,
          simple(boxed(returnType)));
      return false;
    }
    return true;
  }

  /** Checks that a method has no parameter and no type parameter. */
  private boolean checkNoParameters(ExecutableElement method, String annotation) {
    return checkNoParameters(method, method, annotation);
  }

  /**
   * Checks that a method has no parameter and no type parameter.
   *
   * @param element where to report the error
   * @param method the method
   * @param what what the error names before the method, such as {@code @Derived}
   * @return whether the method has neither
   */
  private boolean checkNoParameters(Element element, ExecutableElement method, String what) {
    if (!method.getParameters().isEmpty() || !method.getTypeParameters().isEmpty()) {
      error(
          element,
          "%s %s() must not take parameters or type parameters.",
          what,
          method.getSimpleName());
      return false;
    }
    return true;
  }

  /**
   * Checks that a method or constructor that generated code calls declares no checked exception.
   *
   * @param element where to report the error
   * @param executable the method or constructor
   * @param what what the error names, such as {@code @Derived host()}
   * @param why why generated code cannot call it if it throws
   * @return whether it declares no checked exception
   */
  private boolean checkUnchecked(
      Element element, ExecutableElement executable, String what, String why) {
    TypeMirror runtimeException =
        this.elements.getTypeElement("java.lang.RuntimeException").asType();
    TypeMirror error = this.elements.getTypeElement("java.lang.Error").asType();
    for (TypeMirror thrown : executable.getThrownTypes()) {
      if (!this.types.isSubtype(thrown, runtimeException) && !this.types.isSubtype(thrown, error)) {
        error(
            element, "%s must not throw the checked exception %s: %s.", what, simple(thrown), why);
        return false;
      }
    }
    return true;
  }

  /** Checks the shape of a key or family accessor: abstract, without parameters. */
  private boolean checkAccessor(ExecutableElement method, String annotation) {
    String accessor = method.getSimpleName() + "()";
    if (!method.getModifiers().contains(ABSTRACT)) {
      error(
          method,
          "%s %s must be abstract: the generated classes implement it.",
          annotation,
          accessor);
      return false;
    }
    return checkNoParameters(method, annotation);
  }

  private String lifecycle(
      ExecutableElement method, AnnotationMirror annotation, String groupLifecycle) {
    AnnotationValue value = value(annotation, "lifecycle");
    @SuppressWarnings("unchecked")
    List<? extends AnnotationValue> lifecycles = (List<? extends AnnotationValue>) value.getValue();
    if (lifecycles.size() > 1) {
      StringJoiner joiner = new StringJoiner(", ");
      for (AnnotationValue lifecycle : lifecycles) {
        joiner.add(((VariableElement) lifecycle.getValue()).getSimpleName());
      }
      error(
          method,
          annotation,
          value,
          "%s() declares the lifecycles %s; declare one, or none for the lifecycle of the group.",
          method.getSimpleName(),
          joiner);
      return groupLifecycle;
    }
    return lifecycles.isEmpty()
        ? groupLifecycle
        : ((VariableElement) lifecycles.get(0).getValue()).getSimpleName().toString();
  }

  private void checkConstructor(TypeElement group) {
    List<ExecutableElement> constructors = constructorsIn(group.getEnclosedElements());
    for (ExecutableElement constructor : constructors) {
      if (constructor.getParameters().isEmpty() && !constructor.getModifiers().contains(PRIVATE)) {
        checkUnchecked(
            group,
            constructor,
            group.getSimpleName() + "()",
            "its generated implementations call it");
        return;
      }
    }
    if (!constructors.isEmpty()) {
      error(
          group,
          "%s needs a non-private constructor without parameter: its implementations extend it.",
          group.getSimpleName());
    }
  }

  private void checkKey(TypeElement group) {
    String name = group.getSimpleName().toString();
    String field = keyField(name);
    for (VariableElement variable : fieldsIn(group.getEnclosedElements())) {
      if (variable.getSimpleName().contentEquals(field)
          && variable.getModifiers().containsAll(asList(PUBLIC, STATIC, FINAL))
          && isKeyOf(variable.asType(), group)) {
        return;
      }
    }
    error(
        group,
        "%1$s must declare its key; add: public static final ConfigGroupKey<%1$s> %2$s ="
            + " %3$s.INSTANCE;",
        name,
        field,
        GroupWriter.descriptorName(name));
  }

  /** Tells whether a type is the {@code ConfigGroupKey} of a group. */
  private boolean isKeyOf(TypeMirror type, TypeElement group) {
    if (!isType(type, CONFIG_GROUP_KEY)) {
      return false;
    }
    List<? extends TypeMirror> arguments = ((DeclaredType) type).getTypeArguments();
    return arguments.size() == 1 && this.types.isSameType(arguments.get(0), group.asType());
  }

  /** Returns the public constructor without parameter of a class, or null. */
  private static ExecutableElement publicNoArgConstructor(TypeElement type) {
    for (ExecutableElement constructor : constructorsIn(type.getEnclosedElements())) {
      if (constructor.getParameters().isEmpty() && constructor.getModifiers().contains(PUBLIC)) {
        return constructor;
      }
    }
    return null;
  }

  /** Returns the type argument of the {@code ValueParser} a parser implements, or null. */
  private TypeMirror parsedType(TypeMirror type) {
    for (TypeMirror supertype : this.types.directSupertypes(type)) {
      if (isType(supertype, VALUE_PARSER)) {
        List<? extends TypeMirror> arguments = ((DeclaredType) supertype).getTypeArguments();
        return arguments.size() == 1 && arguments.get(0).getKind() == DECLARED
            ? arguments.get(0)
            : null;
      }
      TypeMirror parsed = parsedType(supertype);
      if (parsed != null) {
        return parsed;
      }
    }
    return null;
  }

  private TypeMirror boxed(TypeMirror type) {
    return type.getKind().isPrimitive()
        ? this.types.boxedClass((PrimitiveType) type).asType()
        : type;
  }

  /** Returns the source of a type with simple names, for messages. */
  private static String simple(TypeMirror type) {
    if (type.getKind() != DECLARED) {
      return type.toString();
    }
    DeclaredType declared = (DeclaredType) type;
    String name = declared.asElement().getSimpleName().toString();
    if (declared.getTypeArguments().isEmpty()) {
      return name;
    }
    StringJoiner joiner = new StringJoiner(", ", name + "<", ">");
    for (TypeMirror argument : declared.getTypeArguments()) {
      joiner.add(simple(argument));
    }
    return joiner.toString();
  }

  /** Returns the qualified name of the {@code Nullable} annotation of a method, or null. */
  private static String nullable(ExecutableElement method) {
    List<AnnotationMirror> annotations = new ArrayList<>(method.getAnnotationMirrors());
    annotations.addAll(method.getReturnType().getAnnotationMirrors());
    for (AnnotationMirror annotation : annotations) {
      TypeElement type = (TypeElement) annotation.getAnnotationType().asElement();
      if (type.getSimpleName().contentEquals("Nullable")) {
        return type.getQualifiedName().toString();
      }
    }
    return null;
  }

  /**
   * Returns the annotation of a type on an element.
   *
   * @param element the annotated element
   * @param qualifiedName the qualified name of the annotation type
   * @return the annotation, or {@code null} if the element does not have it
   */
  static AnnotationMirror annotation(Element element, String qualifiedName) {
    for (AnnotationMirror annotation : element.getAnnotationMirrors()) {
      if (isType(annotation.getAnnotationType(), qualifiedName)) {
        return annotation;
      }
    }
    return null;
  }

  private AnnotationValue value(AnnotationMirror annotation, String name) {
    for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry :
        this.elements.getElementValuesWithDefaults(annotation).entrySet()) {
      if (entry.getKey().getSimpleName().contentEquals(name)) {
        return entry.getValue();
      }
    }
    throw new IllegalStateException(annotation + " has no attribute " + name);
  }

  private String enumValue(AnnotationMirror annotation, String name) {
    return ((VariableElement) value(annotation, name).getValue()).getSimpleName().toString();
  }

  private void error(Element element, String format, Object... args) {
    this.failed = true;
    this.messager.printMessage(ERROR, String.format(format, args), element);
  }

  private void error(
      Element element,
      AnnotationMirror annotation,
      AnnotationValue value,
      String format,
      Object... args) {
    this.failed = true;
    this.messager.printMessage(ERROR, String.format(format, args), element, annotation, value);
  }
}
