package datadog.config.processor;

import static datadog.config.processor.Names.INTEGER_RANGE_SET;
import static datadog.config.processor.Names.STRING;
import static datadog.config.processor.Names.isType;
import static datadog.config.processor.Names.or;
import static java.util.Arrays.asList;
import static javax.lang.model.element.ElementKind.ENUM;
import static javax.lang.model.element.ElementKind.ENUM_CONSTANT;
import static javax.lang.model.type.TypeKind.DECLARED;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;

/**
 * The Java type a key binds to: which types of the declaration file it accepts, and which declared
 * defaults convert to it.
 *
 * <p>Each declared type binds to the types of its kinds, its primitive forms included, and the
 * declared types that a {@code ValueParser} can parse also bind to the type of any parser.
 */
final class ValueType {
  private static final List<String> PARSABLE = asList("string", "array", "map");
  private static final String PARSER = "a type with a ValueParser";

  /** The kinds of values, each with the declared type it accepts and the Java type it binds to. */
  enum Kind {
    BOOLEAN("boolean", "boolean", "java.lang.Boolean", 0),
    INT("int", "int", "java.lang.Integer", 0),
    LONG("int", "long", "java.lang.Long", 0),
    FLOAT("decimal", "float", "java.lang.Float", 0),
    DOUBLE("decimal", "double", "java.lang.Double", 0),
    STRING("string", null, Names.STRING, 0),
    ENUM("string", null, null, 0),
    INTEGER_RANGES("string", null, INTEGER_RANGE_SET, 0),
    LIST("array", null, Names.LIST, 1),
    SET("array", null, Names.SET, 1),
    MAP("map", null, Names.MAP, 2),
    PARSED(null, null, null, 0);

    private final String declaredType;
    private final String primitive;
    private final String qualifiedName;
    private final int stringArguments;

    /**
     * Creates a kind.
     *
     * @param declaredType the declared type it accepts, or {@code null} for parsed values
     * @param primitive the primitive type it binds to, or {@code null} if it has none
     * @param qualifiedName the class or interface it binds to, or {@code null} for enums and parsed
     *     values
     * @param stringArguments the number of {@code String} type arguments of that type
     */
    Kind(String declaredType, String primitive, String qualifiedName, int stringArguments) {
      this.declaredType = declaredType;
      this.primitive = primitive;
      this.qualifiedName = qualifiedName;
      this.stringArguments = stringArguments;
    }

    /**
     * Returns the declared type of the keys of this kind.
     *
     * @return the declared type, or {@code null} for values parsed by a {@code ValueParser}
     */
    String declaredType() {
      return this.declaredType;
    }

    /** Returns the class or interface type of this kind with simple names, for messages. */
    private String description() {
      if (this == ENUM) {
        return "an enum";
      }
      String name = this.qualifiedName.substring(this.qualifiedName.lastIndexOf('.') + 1);
      return name + typeArguments("String");
    }

    /** Returns the {@code String} type arguments of the type of this kind, or an empty string. */
    private String typeArguments(String string) {
      if (this.stringArguments == 0) {
        return "";
      }
      StringJoiner joiner = new StringJoiner(", ", "<", ">");
      for (int i = 0; i < this.stringArguments; i++) {
        joiner.add(string);
      }
      return joiner.toString();
    }
  }

  private final Kind kind;
  private final String declaredType;
  private final TypeElement element;
  private final TypeMirror parsedType;

  private ValueType(Kind kind, String declaredType, TypeElement element, TypeMirror parsedType) {
    this.kind = kind;
    this.declaredType = declaredType;
    this.element = element;
    this.parsedType = parsedType;
  }

  /**
   * Returns the value type of a built-in conversion.
   *
   * @param type the return type of an accessor, or the type argument of a key family
   * @return the value type, or {@code null} if no built-in conversion gives that type
   */
  static ValueType of(TypeMirror type) {
    if (type.getKind().isPrimitive()) {
      String primitive = type.getKind().name().toLowerCase(Locale.ROOT);
      for (Kind kind : Kind.values()) {
        if (primitive.equals(kind.primitive)) {
          return new ValueType(kind, kind.declaredType, null, null);
        }
      }
      return null;
    }
    if (type.getKind() != DECLARED) {
      return null;
    }
    DeclaredType declared = (DeclaredType) type;
    TypeElement element = (TypeElement) declared.asElement();
    if (element.getKind() == ENUM) {
      return new ValueType(Kind.ENUM, Kind.ENUM.declaredType, element, null);
    }
    for (Kind kind : Kind.values()) {
      if (kind.qualifiedName != null
          && element.getQualifiedName().contentEquals(kind.qualifiedName)
          && strings(declared.getTypeArguments(), kind.stringArguments)) {
        return new ValueType(kind, kind.declaredType, null, null);
      }
    }
    return null;
  }

  /**
   * Returns the value type of a {@code ValueParser}.
   *
   * @param parser the parser class
   * @param parsedType the type the parser returns
   * @param declaredType the declared type of the key, which {@link #parsable} accepts
   * @return the value type
   */
  static ValueType parsed(TypeElement parser, TypeMirror parsedType, String declaredType) {
    return new ValueType(Kind.PARSED, declaredType, parser, parsedType);
  }

  /**
   * Describes the return types a declared type accepts, for error messages.
   *
   * @param declaredType the declared type, which {@link #supported} accepts
   * @return the accepted return types, such as {@code boolean or Boolean}
   */
  static String accepted(String declaredType) {
    List<String> types = new ArrayList<>();
    for (Kind kind : Kind.values()) {
      if (declaredType.equals(kind.declaredType)) {
        if (kind.primitive != null) {
          types.add(kind.primitive);
        }
        types.add(kind.description());
      }
    }
    if (parsable(declaredType)) {
      types.add(PARSER);
    }
    return or(types);
  }

  /**
   * Describes the types that key families support, for error messages.
   *
   * @return the types of the built-in conversions, such as {@code Boolean}
   */
  static String familyTypes() {
    List<String> types = new ArrayList<>();
    for (Kind kind : Kind.values()) {
      if (kind != Kind.PARSED) {
        types.add(kind.description());
      }
    }
    return or(types);
  }

  /**
   * Tells whether a declared type is one config groups can bind.
   *
   * @param declaredType the declared type
   * @return whether a kind of value accepts the declared type
   */
  static boolean supported(String declaredType) {
    for (Kind kind : Kind.values()) {
      if (declaredType.equals(kind.declaredType)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Tells whether keys of a declared type can bind to a type with a {@code ValueParser}.
   *
   * @param declaredType the declared type
   * @return whether the declared type is {@code string}, {@code array} or {@code map}
   */
  static boolean parsable(String declaredType) {
    return PARSABLE.contains(declaredType);
  }

  /**
   * Returns the kind of the value.
   *
   * @return the kind
   */
  Kind kind() {
    return this.kind;
  }

  /**
   * Tells whether keys of a declared type can bind to this type.
   *
   * @param declaredType the declared type
   * @return whether the conversion of this type accepts what the declared type allows
   */
  boolean accepts(String declaredType) {
    return this.kind == Kind.PARSED
        ? parsable(declaredType)
        : this.kind.declaredType.equals(declaredType);
  }

  /**
   * Tells whether a declared default converts to this type. Only their parser can check the
   * defaults of parsed values, so their array defaults are checked to be arrays, and their other
   * defaults are accepted. Non-empty map defaults are accepted.
   *
   * @param raw the raw declared default
   * @return whether the default converts
   */
  boolean converts(String raw) {
    try {
      convert(raw);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** Converts a declared default, and throws an {@link IllegalArgumentException} if it does not. */
  private void convert(String raw) {
    switch (this.kind) {
      case BOOLEAN:
        ValueRules.parseBoolean(raw);
        return;
      case INT:
        Integer.parseInt(raw);
        return;
      case LONG:
        Long.parseLong(raw);
        return;
      case FLOAT:
        Float.parseFloat(raw);
        return;
      case DOUBLE:
        Double.parseDouble(raw);
        return;
      case STRING:
        return;
      case ENUM:
        String constant = ValueRules.enumConstant(raw);
        for (VariableElement field : ElementFilter.fieldsIn(this.element.getEnclosedElements())) {
          if (field.getKind() == ENUM_CONSTANT && field.getSimpleName().contentEquals(constant)) {
            return;
          }
        }
        throw new IllegalArgumentException(raw);
      case INTEGER_RANGES:
        if (!ValueRules.isIntegerRanges(raw)) {
          throw new IllegalArgumentException(raw);
        }
        return;
      case LIST:
      case SET:
        items(raw);
        return;
      case MAP:
        // TODO(CFG-7) Check non-empty map defaults at compile time; no declared map has one today.
        return;
      case PARSED:
        if (this.declaredType.equals("array")) {
          items(raw);
        }
        return;
    }
    throw new IllegalStateException(this.kind.name());
  }

  /**
   * Returns the items of an array default: a JSON array of strings, as the declaration file writes
   * most of them, or comma-separated items, as runtime values are.
   */
  private static List<String> items(String raw) {
    String trimmed = raw.trim();
    if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
      return ValueRules.parseList(raw);
    }
    Object array = JsonReader.read(trimmed);
    if (!(array instanceof List)) {
      throw new IllegalArgumentException(raw);
    }
    List<String> items = new ArrayList<>();
    for (Object item : (List<?>) array) {
      if (!(item instanceof String)) {
        throw new IllegalArgumentException(raw);
      }
      items.add((String) item);
    }
    return items;
  }

  private static boolean strings(List<? extends TypeMirror> arguments, int count) {
    if (arguments.size() != count) {
      return false;
    }
    for (TypeMirror argument : arguments) {
      if (!isType(argument, STRING)) {
        return false;
      }
    }
    return true;
  }
}
