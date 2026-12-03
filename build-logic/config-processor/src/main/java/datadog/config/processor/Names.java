package datadog.config.processor;

import static javax.lang.model.type.TypeKind.DECLARED;

import java.util.List;
import java.util.Locale;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;

/**
 * The qualified names of the types the processor reads and generated code uses, which the processor
 * names as strings since it cannot depend on the config component, and helpers to compare and write
 * them.
 */
final class Names {
  static final String CONFIG = "datadog.config.Config";
  static final String CONFIG_GROUP = "datadog.config.ConfigGroup";
  static final String CONFIG_GROUP_KEY = "datadog.config.ConfigGroupKey";
  static final String CONFIG_KEY = "datadog.config.ConfigKey";
  static final String CONFIG_KEY_FAMILY = "datadog.config.ConfigKeyFamily";
  static final String DERIVED = "datadog.config.Derived";
  static final String INTEGER_RANGE_SET = "datadog.config.IntegerRangeSet";
  static final String KEY_FAMILY = "datadog.config.KeyFamily";
  static final String LIFECYCLE = "datadog.config.Lifecycle";
  static final String RESOLUTION = "datadog.config.Resolution";
  static final String VALUE_PARSER = "datadog.config.ValueParser";
  static final String CONFIG_INTERNALS = "datadog.config.internal.ConfigInternals";
  static final String CONVERSION = "datadog.config.internal.Conversion";
  static final String FAMILY_SPEC = "datadog.config.internal.FamilySpec";
  static final String GROUP_DESCRIPTOR = "datadog.config.internal.GroupDescriptor";
  static final String KEY_SPEC = "datadog.config.internal.KeySpec";
  static final String MAP_FORMAT = "datadog.config.internal.MapFormat";
  static final String VALUE_PARSING = "datadog.config.internal.ValueParsing";
  static final String GENERATED = "datadog.trace.api.internal.Generated";
  static final String ARRAYS = "java.util.Arrays";
  static final String CLASS = "java.lang.Class";
  static final String COLLECTIONS = "java.util.Collections";
  static final String LINKED_HASH_SET = "java.util.LinkedHashSet";
  static final String LIST = "java.util.List";
  static final String MAP = "java.util.Map";
  static final String NULL_POINTER_EXCEPTION = "java.lang.NullPointerException";
  static final String SET = "java.util.Set";
  static final String STRING = "java.lang.String";

  private Names() {}

  /**
   * Tells whether a type is a class or interface type of a qualified name.
   *
   * @param type the type
   * @param qualifiedName the qualified name of the class or interface
   * @return whether the type is declared by that class or interface, whatever its type arguments
   */
  static boolean isType(TypeMirror type, String qualifiedName) {
    return type.getKind() == DECLARED
        && ((TypeElement) ((DeclaredType) type).asElement())
            .getQualifiedName()
            .contentEquals(qualifiedName);
  }

  /**
   * Joins the items of a list as a sentence does, such as {@code a, b or c}.
   *
   * @param items the items, at least one
   * @return the items separated by commas, the last one by {@code or}
   */
  static String or(List<String> items) {
    int last = items.size() - 1;
    return last == 0
        ? items.get(0)
        : String.join(", ", items.subList(0, last)) + " or " + items.get(last);
  }

  /**
   * Returns the constant name of an accessor name.
   *
   * @param name a camel case name, such as {@code configuredEndpoint}
   * @return the upper snake case name, such as {@code CONFIGURED_ENDPOINT}
   */
  static String constant(String name) {
    StringBuilder constant = new StringBuilder();
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (i > 0 && Character.isUpperCase(c)) {
        char previous = name.charAt(i - 1);
        boolean nextIsLower = i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1));
        if (Character.isLowerCase(previous)
            || Character.isDigit(previous)
            || (Character.isUpperCase(previous) && nextIsLower)) {
          constant.append('_');
        }
      }
      constant.append(c);
    }
    return constant.toString().toUpperCase(Locale.ROOT);
  }

  /**
   * Returns the name of the key field that a group declares.
   *
   * @param group the simple name of the group, such as {@code AIGuardConfig}
   * @return the upper snake case name with a {@code _DESC} suffix, such as {@code
   *     AI_GUARD_CONFIG_DESC}
   */
  static String keyField(String group) {
    return constant(group) + "_DESC";
  }

  /**
   * Returns a Java string literal.
   *
   * @param value the string
   * @return the quoted and escaped literal
   */
  static String quote(String value) {
    StringBuilder literal = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"':
          literal.append("\\\"");
          break;
        case '\\':
          literal.append("\\\\");
          break;
        case '\n':
          literal.append("\\n");
          break;
        case '\r':
          literal.append("\\r");
          break;
        case '\t':
          literal.append("\\t");
          break;
        case '\b':
          literal.append("\\b");
          break;
        case '\f':
          literal.append("\\f");
          break;
        default:
          if (c < 0x20 || c > 0x7e) {
            literal.append(String.format("\\u%04x", (int) c));
          } else {
            literal.append(c);
          }
      }
    }
    return literal.append('"').toString();
  }
}
