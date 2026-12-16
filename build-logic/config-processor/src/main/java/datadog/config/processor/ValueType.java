package datadog.config.processor;

import static datadog.config.processor.Names.ARRAYS;
import static datadog.config.processor.Names.COLLECTIONS;
import static datadog.config.processor.Names.CONVERSION;
import static datadog.config.processor.Names.INTEGER_RANGE_SET;
import static datadog.config.processor.Names.LINKED_HASH_SET;
import static datadog.config.processor.Names.MAP_FORMAT;
import static datadog.config.processor.Names.STRING;
import static datadog.config.processor.Names.VALUE_PARSING;
import static datadog.config.processor.Names.isType;
import static datadog.config.processor.Names.or;
import static datadog.config.processor.Names.quote;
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
 * The Java type a key binds to: which types of the declaration file it accepts, its conversion and
 * how its declared default is written in generated code.
 *
 * <p>Each declared type binds to the types of its kinds, its primitive forms included, and the
 * declared types that a {@code ValueParser} can parse also bind to the type of any parser.
 */
final class ValueType {
  private static final List<String> PARSABLE = asList("string", "array", "map");
  private static final String PARSER = "a type with a ValueParser";

  /** The kinds of values, each with the declared type it accepts and the Java type it binds to. */
  enum Kind {
    BOOLEAN("boolean", "boolean", "java.lang.Boolean", 0, "BOOLEAN"),
    INT("int", "int", "java.lang.Integer", 0, "INTEGER"),
    LONG("int", "long", "java.lang.Long", 0, "LONG"),
    FLOAT("decimal", "float", "java.lang.Float", 0, "FLOAT"),
    DOUBLE("decimal", "double", "java.lang.Double", 0, "DOUBLE"),
    STRING("string", null, Names.STRING, 0, "STRING"),
    ENUM("string", null, null, 0, null),
    INTEGER_RANGES("string", null, INTEGER_RANGE_SET, 0, "INTEGER_RANGES"),
    LIST("array", null, Names.LIST, 1, "LIST"),
    SET("array", null, Names.SET, 1, "SET"),
    MAP("map", null, Names.MAP, 2, null),
    PARSED(null, null, null, 0, null);

    private final String declaredType;
    private final String primitive;
    private final String qualifiedName;
    private final int stringArguments;
    private final String conversion;

    /**
     * Creates a kind.
     *
     * @param declaredType the declared type it accepts, or {@code null} for parsed values
     * @param primitive the primitive type it binds to, or {@code null} if it has none
     * @param qualifiedName the class or interface it binds to, or {@code null} for enums and parsed
     *     values
     * @param stringArguments the number of {@code String} type arguments of that type
     * @param conversion the constant of {@code Conversion} for it, or {@code null} for the
     *     conversions that take an argument
     */
    Kind(
        String declaredType,
        String primitive,
        String qualifiedName,
        int stringArguments,
        String conversion) {
      this.declaredType = declaredType;
      this.primitive = primitive;
      this.qualifiedName = qualifiedName;
      this.stringArguments = stringArguments;
      this.conversion = conversion;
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
      literal(null, raw);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * Returns the type argument of the specs of keys of this type.
   *
   * @param file the generated unit
   * @return the boxed type, such as {@code Integer}
   */
  String specType(JavaFile file) {
    switch (this.kind) {
      case ENUM:
        return file.type(this.element);
      case PARSED:
        return file.type(this.parsedType);
      default:
        return file.type(this.kind.qualifiedName) + this.kind.typeArguments(file.type(STRING));
    }
  }

  /**
   * Returns the conversion of the raw values of keys of this type.
   *
   * @param file the generated unit
   * @return the source of the {@code Conversion}
   */
  String conversion(JavaFile file) {
    String conversion = file.type(CONVERSION);
    switch (this.kind) {
      case ENUM:
        return conversion + ".enumOf(" + file.type(this.element) + ".class)";
      case MAP:
        return conversion + ".map(" + file.type(MAP_FORMAT) + ".KEY_VALUE)";
      case PARSED:
        return conversion + ".parsedBy(new " + file.type(this.element) + "())";
      default:
        return conversion + "." + this.kind.conversion;
    }
  }

  /**
   * Returns the source of a declared default, converted to this type.
   *
   * @param file the generated unit
   * @param raw the raw declared default, which {@link #converts} accepts
   * @return the source of the default value
   */
  String defaultValue(JavaFile file, String raw) {
    return literal(file, raw);
  }

  /** Converts a declared default, and returns its source if a unit is given. */
  private String literal(JavaFile file, String raw) {
    boolean render = file != null;
    switch (this.kind) {
      case BOOLEAN:
        return Boolean.toString(ValueRules.parseBoolean(raw));
      case INT:
        return Integer.toString(Integer.parseInt(raw));
      case LONG:
        return Long.parseLong(raw) + "L";
      case FLOAT:
        float floatValue = Float.parseFloat(raw);
        if (Float.isNaN(floatValue) || Float.isInfinite(floatValue)) {
          return "Float." + special(floatValue);
        }
        return floatValue + "f";
      case DOUBLE:
        double doubleValue = Double.parseDouble(raw);
        if (Double.isNaN(doubleValue) || Double.isInfinite(doubleValue)) {
          return "Double." + special(doubleValue);
        }
        return Double.toString(doubleValue);
      case STRING:
        return quote(raw);
      case ENUM:
        String constant = ValueRules.enumConstant(raw);
        for (VariableElement field : ElementFilter.fieldsIn(this.element.getEnclosedElements())) {
          if (field.getKind() == ENUM_CONSTANT && field.getSimpleName().contentEquals(constant)) {
            return render ? file.type(this.element) + "." + constant : constant;
          }
        }
        throw new IllegalArgumentException(raw);
      case INTEGER_RANGES:
        if (!ValueRules.isIntegerRanges(raw)) {
          throw new IllegalArgumentException(raw);
        }
        if (!render) {
          return raw;
        }
        return file.type(INTEGER_RANGE_SET)
            + ".of("
            + file.staticMethod(VALUE_PARSING, "parseIntegerRangeSet")
            + "("
            + quote(raw)
            + "))";
      case LIST:
      case SET:
        List<String> items = items(raw);
        if (!render) {
          return raw;
        }
        if (items.isEmpty()) {
          return file.staticMethod(COLLECTIONS, this.kind == Kind.LIST ? "emptyList" : "emptySet")
              + "()";
        }
        StringJoiner joiner =
            new StringJoiner(", ", file.staticMethod(ARRAYS, "asList") + "(", ")");
        for (String item : items) {
          joiner.add(quote(item));
        }
        return this.kind == Kind.LIST
            ? file.staticMethod(COLLECTIONS, "unmodifiableList") + "(" + joiner + ")"
            : file.staticMethod(COLLECTIONS, "unmodifiableSet")
                + "(new "
                + file.type(LINKED_HASH_SET)
                + "<>("
                + joiner
                + "))";
      case MAP:
        if (!render) {
          return raw;
        }
        if (raw.trim().isEmpty()) {
          return file.staticMethod(COLLECTIONS, "emptyMap") + "()";
        }
        // TODO(CFG-7) Check non-empty map defaults at compile time; no declared map has one today.
        return file.staticMethod(COLLECTIONS, "unmodifiableMap")
            + "("
            + file.staticMethod(VALUE_PARSING, "parseMap")
            + "("
            + quote(raw)
            + ", ':'))";
      case PARSED:
        String value = this.declaredType.equals("array") ? String.join(",", items(raw)) : raw;
        return render ? "new " + file.type(this.element) + "().parse(" + quote(value) + ")" : value;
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

  private static String special(double value) {
    if (Double.isNaN(value)) {
      return "NaN";
    }
    return value > 0 ? "POSITIVE_INFINITY" : "NEGATIVE_INFINITY";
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
