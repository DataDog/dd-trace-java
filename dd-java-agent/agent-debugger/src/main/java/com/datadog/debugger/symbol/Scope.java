package com.datadog.debugger.symbol;

import com.squareup.moshi.Json;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A node of the symbol database tree. Serialized to JSON by {@link ScopeAdapter}, which writes the
 * backend's filter fields first.
 */
public class Scope {

  public static class LineRange {
    final int start;
    final int end;

    public LineRange(int start, int end) {
      this.start = start;
      this.end = end;
    }
  }

  @Json(name = "scope_type")
  private final ScopeType scopeType;

  @Json(name = "source_file")
  private final String sourceFile;

  @Json(name = "start_line")
  private final int startLine;

  @Json(name = "end_line")
  private final int endLine;

  @Json(name = "has_injectible_lines")
  private final boolean hasInjectibleLines;

  @Json(name = "injectible_lines")
  private final List<LineRange> injectibleLines;

  private final String name;

  @Json(name = "language_specifics")
  private final LanguageSpecifics languageSpecifics;

  private final List<Symbol> symbols;
  private final List<Scope> scopes;

  public Scope(
      ScopeType scopeType,
      String sourceFile,
      int startLine,
      int endLine,
      String name,
      boolean hasInjectibleLines,
      List<LineRange> injectibleLines,
      LanguageSpecifics languageSpecifics,
      List<Symbol> symbols,
      List<Scope> scopes) {
    this.scopeType = scopeType;
    this.sourceFile = sourceFile;
    this.startLine = startLine;
    this.endLine = endLine;
    this.name = name;
    this.hasInjectibleLines = hasInjectibleLines;
    this.injectibleLines = injectibleLines;
    this.languageSpecifics = languageSpecifics;
    this.symbols = symbols;
    this.scopes = scopes;
  }

  public ScopeType getScopeType() {
    return scopeType;
  }

  public String getSourceFile() {
    return sourceFile;
  }

  public int getStartLine() {
    return startLine;
  }

  public int getEndLine() {
    return endLine;
  }

  public String getName() {
    return name;
  }

  public boolean hasInjectibleLines() {
    return hasInjectibleLines;
  }

  public List<LineRange> getInjectibleLines() {
    return injectibleLines;
  }

  public LanguageSpecifics getLanguageSpecifics() {
    return languageSpecifics;
  }

  public List<Symbol> getSymbols() {
    return symbols;
  }

  public List<Scope> getScopes() {
    return scopes;
  }

  @Override
  public String toString() {
    return "Scope{"
        + "scopeType="
        + scopeType
        + ", sourceFile='"
        + sourceFile
        + '\''
        + ", startLine="
        + startLine
        + ", endLine="
        + endLine
        + ", name='"
        + name
        + '\''
        + ", languageSpecifics="
        + languageSpecifics
        + ", symbols="
        + symbols
        + ", scopes="
        + scopes
        + '}';
  }

  public static Builder builder(
      ScopeType scopeType, String sourceFile, int startLine, int endLine) {
    return new Builder(scopeType, sourceFile, startLine, endLine);
  }

  public static class Builder {
    private final ScopeType scopeType;
    private final String sourceFile;
    private final int startLine;
    private final int endLine;
    private String name;
    private boolean hasInjectibleLines;
    private List<LineRange> injectibleLines;
    private LanguageSpecifics languageSpecifics;
    private List<Symbol> symbols;
    private List<Scope> scopes;

    public Builder(ScopeType scopeType, String sourceFile, int startLine, int endLine) {
      this.scopeType = scopeType;
      this.sourceFile = sourceFile;
      this.startLine = startLine;
      this.endLine = endLine;
    }

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder hasInjectibleLines(boolean hasInjectibleLines) {
      this.hasInjectibleLines = hasInjectibleLines;
      return this;
    }

    public Builder injectibleLines(List<LineRange> injectibleLines) {
      this.injectibleLines = injectibleLines;
      return this;
    }

    public Builder languageSpecifics(LanguageSpecifics languageSpecifics) {
      this.languageSpecifics = languageSpecifics;
      return this;
    }

    public Builder symbols(List<Symbol> symbols) {
      this.symbols = symbols;
      return this;
    }

    public Builder scopes(List<Scope> scopes) {
      this.scopes = scopes;
      return this;
    }

    public Scope build() {
      return new Scope(
          scopeType,
          sourceFile,
          startLine,
          endLine,
          name,
          hasInjectibleLines,
          injectibleLines,
          languageSpecifics,
          symbols,
          scopes);
    }
  }

  /**
   * Adapter that writes the fields the backend filters scopes on ({@code scope_type}, {@code name},
   * {@code source_file}) before the bulky ones ({@code injectible_lines}, {@code
   * language_specifics}, {@code symbols}, {@code scopes}), so that the backend can decide whether
   * it needs a scope before reading its bulky fields. Serialization and deserialization are
   * delegated to Moshi's reflective adapter, which writes fields alphabetically; this adapter only
   * reorders them following {@link #FIELD_ORDER}. A field missing from {@link #FIELD_ORDER} is
   * still written, after the listed ones.
   */
  public static class ScopeAdapter extends JsonAdapter<Scope> {
    public static final JsonAdapter.Factory FACTORY =
        (type, annotations, moshi) ->
            type == Scope.class && annotations.isEmpty()
                ? new ScopeAdapter(
                    moshi.nextAdapter(ScopeAdapter.FACTORY, Scope.class, annotations))
                : null;

    private static final String[] FIELD_ORDER = {
      "scope_type",
      "name",
      "source_file",
      "start_line",
      "end_line",
      "has_injectible_lines",
      "injectible_lines",
      "language_specifics",
      "symbols",
      "scopes"
    };

    private final JsonAdapter<Scope> delegate;

    ScopeAdapter(JsonAdapter<Scope> delegate) {
      this.delegate = delegate;
    }

    @Override
    public Scope fromJson(JsonReader reader) throws IOException {
      return delegate.fromJson(reader);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void toJson(JsonWriter writer, Scope value) throws IOException {
      if (value == null) {
        writer.nullValue();
        return;
      }
      // Child scopes go through this adapter too, so they are already ordered in the tree.
      JsonAdapter<Scope> adapter =
          writer.getSerializeNulls() ? delegate.serializeNulls() : delegate;
      Map<String, Object> fields = (Map<String, Object>) adapter.toJsonValue(value);
      Map<String, Object> ordered = new LinkedHashMap<>();
      for (String field : FIELD_ORDER) {
        if (fields.containsKey(field)) {
          ordered.put(field, fields.remove(field));
        }
      }
      ordered.putAll(fields);
      writer.jsonValue(ordered);
    }
  }
}
