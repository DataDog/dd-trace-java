package datadog.config.processor;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The keys of the declaration file, {@code metadata/supported-configurations.json}. */
final class Declarations {
  private final String file;
  private final Map<String, Declaration> keys;
  private final Map<String, String> deprecations;

  private Declarations(
      String file, Map<String, Declaration> keys, Map<String, String> deprecations) {
    this.file = file;
    this.keys = keys;
    this.deprecations = deprecations;
  }

  /**
   * Reads a declaration file.
   *
   * @param path the path of the file
   * @return the declarations
   * @throws IOException if the file cannot be read
   * @throws IllegalArgumentException if the file does not have the declaration schema
   */
  static Declarations read(Path path) throws IOException {
    Object document = JsonReader.read(new String(Files.readAllBytes(path), UTF_8));
    Map<String, Object> root = map(document, "the document");
    Map<String, Declaration> keys = new LinkedHashMap<>();
    for (Map.Entry<String, Object> key :
        map(root.get("supportedConfigurations"), "supportedConfigurations").entrySet()) {
      List<Object> entries = list(key.getValue(), key.getKey());
      if (entries.isEmpty()) {
        throw new IllegalArgumentException(key.getKey() + " has no entry");
      }
      // TODO(CFG-6) Pick the entry of the version Java implements once a key declares several.
      Map<String, Object> entry = map(entries.get(0), key.getKey());
      Object defaultValue = entry.get("default");
      List<String> aliases = new ArrayList<>();
      Object aliasList = entry.get("aliases");
      if (aliasList != null) {
        for (Object alias : list(aliasList, key.getKey() + " aliases")) {
          aliases.add(String.valueOf(alias));
        }
      }
      keys.put(
          key.getKey(),
          new Declaration(
              key.getKey(),
              String.valueOf(entry.get("type")),
              defaultValue == null ? null : String.valueOf(defaultValue),
              aliases,
              Boolean.TRUE.equals(entry.get("sensitive"))));
    }
    Map<String, String> deprecations = new LinkedHashMap<>();
    Object deprecated = root.get("deprecations");
    if (deprecated != null) {
      for (Map.Entry<String, Object> entry : map(deprecated, "deprecations").entrySet()) {
        deprecations.put(entry.getKey(), String.valueOf(entry.getValue()));
      }
    }
    Path absolute = path.toAbsolutePath();
    Path parent = absolute.getParent();
    String file =
        parent == null || parent.getFileName() == null
            ? String.valueOf(absolute.getFileName())
            : parent.getFileName() + "/" + absolute.getFileName();
    return new Declarations(file, keys, deprecations);
  }

  /**
   * Returns the name of the declaration file for messages.
   *
   * @return the file name with its directory, such as {@code
   *     metadata/supported-configurations.json}
   */
  String file() {
    return this.file;
  }

  /**
   * Returns the declaration of a key.
   *
   * @param name the declaration name
   * @return the declaration, or {@code null} if the key is not declared
   */
  Declaration get(String name) {
    return this.keys.get(name);
  }

  /**
   * Returns every declared key.
   *
   * @return the declarations, in file order
   */
  Collection<Declaration> all() {
    return this.keys.values();
  }

  /**
   * Returns the replacement of a deprecated key.
   *
   * @param name the declaration name
   * @return the key to use instead, or {@code null} if the key is not deprecated
   */
  String replacement(String name) {
    return this.deprecations.get(name);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value, String what) {
    if (!(value instanceof Map)) {
      throw new IllegalArgumentException(what + " must be a JSON object");
    }
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object value, String what) {
    if (!(value instanceof List)) {
      throw new IllegalArgumentException(what + " must be a JSON array");
    }
    return (List<Object>) value;
  }

  /** One declared key. */
  static final class Declaration {
    private final String name;
    private final String type;
    private final String defaultValue;
    private final List<String> aliases;
    private final boolean sensitive;

    /**
     * Creates a declaration.
     *
     * @param name the declaration name, such as {@code DD_SITE}
     * @param type the declared type: {@code boolean}, {@code int}, {@code decimal}, {@code string},
     *     {@code array} or {@code map}
     * @param defaultValue the raw declared default, or {@code null} if the key has none
     * @param aliases the aliases, in lookup order
     * @param sensitive {@code true} if sensitive, {@code false} otherwise
     */
    Declaration(
        String name, String type, String defaultValue, List<String> aliases, boolean sensitive) {
      this.name = name;
      this.type = type;
      this.defaultValue = defaultValue;
      this.aliases = aliases;
      this.sensitive = sensitive;
    }

    /**
     * Returns the declaration name.
     *
     * @return the name, such as {@code DD_SITE}
     */
    String name() {
      return this.name;
    }

    /**
     * Returns the declared type.
     *
     * @return {@code boolean}, {@code int}, {@code decimal}, {@code string}, {@code array} or
     *     {@code map}
     */
    String type() {
      return this.type;
    }

    /**
     * Returns the declared default.
     *
     * @return the raw default, or {@code null} if the key has none
     */
    String defaultValue() {
      return this.defaultValue;
    }

    /**
     * Returns the aliases of the key.
     *
     * @return the aliases, in lookup order
     */
    List<String> aliases() {
      return this.aliases;
    }

    /**
     * Tells whether the value of the key must be redacted.
     *
     * @return whether the key is sensitive
     */
    boolean sensitive() {
      return this.sensitive;
    }
  }
}
