package datadog.config.processor;

import static javax.lang.model.element.ElementKind.PACKAGE;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;

/**
 * One generated compilation unit: it hands out the names of the types and static members its body
 * uses, importing them unless a name in scope would shadow them, and renders the imports.
 */
final class JavaFile {
  private final String packageName;
  private final Elements elements;
  private final Set<String> reservedTypes = new HashSet<>();
  private final Set<String> inheritedTypes = new HashSet<>();
  private final Set<String> fields = new HashSet<>();
  private final Set<String> methods = new HashSet<>();
  private final Map<String, String> types = new HashMap<>();
  private final Map<String, String> members = new HashMap<>();
  private final Set<String> imports = new TreeSet<>();
  private final Set<String> staticImports = new TreeSet<>();

  /**
   * Starts a compilation unit.
   *
   * @param packageName the package of the unit
   * @param elements the element utilities, to find the types of the package
   */
  JavaFile(String packageName, Elements elements) {
    this.packageName = packageName;
    this.elements = elements;
  }

  /**
   * Declares a type of the package that the unit uses by its simple name.
   *
   * @param simpleName the simple name of the type
   */
  void packageType(String simpleName) {
    this.types.put(simpleName, qualify(simpleName));
  }

  /**
   * Declares a nested class of the unit, under a simple name that no type the unit names by its
   * simple name has, so that other types of that name are written qualified. Call it before handing
   * out type names.
   *
   * @param simpleName the preferred simple name
   * @return the simple name of the class: the preferred one, with a number appended if it is taken
   */
  String nestedType(String simpleName) {
    String name = simpleName;
    for (int i = 2; this.types.containsKey(name) || this.reservedTypes.contains(name); i++) {
      name = simpleName + i;
    }
    this.reservedTypes.add(name);
    return name;
  }

  /**
   * Declares a member type that the classes of the unit inherit, and can name by its simple name.
   *
   * @param type the member type
   */
  void inheritType(TypeElement type) {
    this.inheritedTypes.add(type.getQualifiedName().toString());
    this.reservedTypes.add(type.getSimpleName().toString());
  }

  /**
   * Declares a field name in scope, which a static import of that name would not reach.
   *
   * @param name the field name
   */
  void shadowField(String name) {
    this.fields.add(name);
  }

  /**
   * Declares a method name in scope, which a static import of that name would not reach.
   *
   * @param name the method name
   */
  void shadowMethod(String name) {
    this.methods.add(name);
  }

  /**
   * Returns the name to write for a top-level type.
   *
   * @param qualifiedName the qualified name of the type
   * @return its simple name, imported if needed, or its qualified name if that is taken
   */
  String type(String qualifiedName) {
    int dot = qualifiedName.lastIndexOf('.');
    return type(qualifiedName, qualifiedName.substring(dot + 1), qualifiedName.substring(0, dot));
  }

  /**
   * Returns the name to write for a type.
   *
   * @param type the type
   * @return its simple name, imported if needed, or its canonical name if that is taken
   */
  String type(TypeElement type) {
    String qualifiedName = type.getQualifiedName().toString();
    String simpleName = type.getSimpleName().toString();
    if (this.inheritedTypes.contains(qualifiedName)) {
      return simpleName;
    }
    Element enclosing = type.getEnclosingElement();
    String typePackage = this.elements.getPackageOf(type).getQualifiedName().toString();
    if (enclosing.getKind() == PACKAGE) {
      return type(qualifiedName, simpleName, typePackage);
    }
    if (!claim(simpleName, qualifiedName)) {
      return qualifiedName;
    }
    this.imports.add(qualifiedName);
    return simpleName;
  }

  /**
   * Returns the source of a type, with the names of its types handed out by this unit.
   *
   * @param type the type
   * @return the source, such as {@code List<String>}
   */
  String type(TypeMirror type) {
    switch (type.getKind()) {
      case BOOLEAN:
      case BYTE:
      case CHAR:
      case DOUBLE:
      case FLOAT:
      case INT:
      case LONG:
      case SHORT:
      case VOID:
        return type.getKind().name().toLowerCase(Locale.ROOT);
      case ARRAY:
        return type(((ArrayType) type).getComponentType()) + "[]";
      case DECLARED:
        DeclaredType declared = (DeclaredType) type;
        String name = type((TypeElement) declared.asElement());
        List<? extends TypeMirror> arguments = declared.getTypeArguments();
        if (arguments.isEmpty()) {
          return name;
        }
        StringJoiner joiner = new StringJoiner(", ", name + "<", ">");
        for (TypeMirror argument : arguments) {
          joiner.add(type(argument));
        }
        return joiner.toString();
      case WILDCARD:
        WildcardType wildcard = (WildcardType) type;
        if (wildcard.getExtendsBound() != null) {
          return "? extends " + type(wildcard.getExtendsBound());
        }
        return wildcard.getSuperBound() != null ? "? super " + type(wildcard.getSuperBound()) : "?";
      default:
        return type.toString();
    }
  }

  /**
   * Returns the name to write for a static field.
   *
   * @param owner the qualified name of the class of the field
   * @param name the field name
   * @return the field name, statically imported, or qualified by its class if it is shadowed
   */
  String staticField(String owner, String name) {
    return member(owner, name, this.fields.contains(name));
  }

  /**
   * Returns the name to write for a static method.
   *
   * @param owner the qualified name of the class of the method
   * @param name the method name
   * @return the method name, statically imported, or qualified by its class if it is shadowed
   */
  String staticMethod(String owner, String name) {
    return member(owner, name, this.methods.contains(name));
  }

  /**
   * Renders the unit.
   *
   * @param body the type declarations of the unit
   * @return the source of the unit
   */
  String render(String body) {
    StringBuilder source = new StringBuilder("package ").append(this.packageName).append(";\n\n");
    for (String member : this.staticImports) {
      source.append("import static ").append(member).append(";\n");
    }
    if (!this.staticImports.isEmpty()) {
      source.append('\n');
    }
    for (String type : this.imports) {
      source.append("import ").append(type).append(";\n");
    }
    if (!this.imports.isEmpty()) {
      source.append('\n');
    }
    return source.append(body).toString();
  }

  private String type(String qualifiedName, String simpleName, String typePackage) {
    if (!claim(simpleName, qualifiedName)) {
      return qualifiedName;
    }
    boolean javaLang = typePackage.equals("java.lang");
    if (javaLang
        && !qualifiedName.equals(qualify(simpleName))
        && this.elements.getTypeElement(qualify(simpleName)) != null) {
      this.types.put(simpleName, qualify(simpleName));
      return qualifiedName;
    }
    if (!javaLang && !typePackage.equals(this.packageName)) {
      this.imports.add(qualifiedName);
    }
    return simpleName;
  }

  /** Takes a simple name for a type, unless another type or a declaration of the unit has it. */
  private boolean claim(String simpleName, String qualifiedName) {
    String claimed = this.types.get(simpleName);
    if (claimed != null) {
      return claimed.equals(qualifiedName);
    }
    if (this.reservedTypes.contains(simpleName)) {
      return false;
    }
    this.types.put(simpleName, qualifiedName);
    return true;
  }

  private String member(String owner, String name, boolean shadowed) {
    String qualifiedName = owner + "." + name;
    String claimed = this.members.get(name);
    if (shadowed || (claimed != null && !claimed.equals(qualifiedName))) {
      return type(owner) + "." + name;
    }
    this.members.put(name, qualifiedName);
    this.staticImports.add(qualifiedName);
    return name;
  }

  private String qualify(String simpleName) {
    return this.packageName.isEmpty() ? simpleName : this.packageName + "." + simpleName;
  }
}
