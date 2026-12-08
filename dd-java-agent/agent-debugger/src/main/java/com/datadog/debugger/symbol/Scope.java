package com.datadog.debugger.symbol;

import com.squareup.moshi.Json;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import com.squareup.moshi.Moshi;
import com.squareup.moshi.Types;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A node of the symbol database tree. Serialized to JSON by {@link ScopeAdapter}, so a field added
 * here must also be added there.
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
   * it needs a scope before reading its bulky fields. Null fields are omitted unless the writer
   * serializes nulls.
   */
  public static class ScopeAdapter extends JsonAdapter<Scope> {
    public static final JsonAdapter.Factory FACTORY =
        (type, annotations, moshi) ->
            type == Scope.class && annotations.isEmpty() ? new ScopeAdapter(moshi) : null;

    private static final JsonReader.Options FIELD_NAMES =
        JsonReader.Options.of(
            "scope_type",
            "name",
            "source_file",
            "start_line",
            "end_line",
            "has_injectible_lines",
            "injectible_lines",
            "language_specifics",
            "symbols",
            "scopes");

    private final JsonAdapter<ScopeType> scopeTypeAdapter;
    private final JsonAdapter<List<LineRange>> lineRangesAdapter;
    private final JsonAdapter<LanguageSpecifics> languageSpecificsAdapter;
    private final JsonAdapter<List<Symbol>> symbolsAdapter;

    public ScopeAdapter(Moshi moshi) {
      scopeTypeAdapter = moshi.adapter(ScopeType.class);
      lineRangesAdapter = moshi.adapter(Types.newParameterizedType(List.class, LineRange.class));
      languageSpecificsAdapter = moshi.adapter(LanguageSpecifics.class);
      symbolsAdapter = moshi.adapter(Types.newParameterizedType(List.class, Symbol.class));
    }

    @Override
    public Scope fromJson(JsonReader reader) throws IOException {
      if (reader.peek() == JsonReader.Token.NULL) {
        return reader.nextNull();
      }
      ScopeType scopeType = null;
      String name = null;
      String sourceFile = null;
      int startLine = 0;
      int endLine = 0;
      boolean hasInjectibleLines = false;
      List<LineRange> injectibleLines = null;
      LanguageSpecifics languageSpecifics = null;
      List<Symbol> symbols = null;
      List<Scope> scopes = null;
      reader.beginObject();
      while (reader.hasNext()) {
        switch (reader.selectName(FIELD_NAMES)) {
          case 0:
            scopeType = scopeTypeAdapter.fromJson(reader);
            break;
          case 1:
            name = nullableString(reader);
            break;
          case 2:
            sourceFile = nullableString(reader);
            break;
          case 3:
            startLine = reader.nextInt();
            break;
          case 4:
            endLine = reader.nextInt();
            break;
          case 5:
            hasInjectibleLines = reader.nextBoolean();
            break;
          case 6:
            injectibleLines = lineRangesAdapter.fromJson(reader);
            break;
          case 7:
            languageSpecifics = languageSpecificsAdapter.fromJson(reader);
            break;
          case 8:
            symbols = symbolsAdapter.fromJson(reader);
            break;
          case 9:
            scopes = readScopes(reader);
            break;
          default:
            reader.skipName();
            reader.skipValue();
        }
      }
      reader.endObject();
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

    private List<Scope> readScopes(JsonReader reader) throws IOException {
      if (reader.peek() == JsonReader.Token.NULL) {
        return reader.nextNull();
      }
      List<Scope> scopes = new ArrayList<>();
      reader.beginArray();
      while (reader.hasNext()) {
        scopes.add(fromJson(reader));
      }
      reader.endArray();
      return scopes;
    }

    private static String nullableString(JsonReader reader) throws IOException {
      return reader.peek() == JsonReader.Token.NULL ? reader.nextNull() : reader.nextString();
    }

    @Override
    public void toJson(JsonWriter writer, Scope value) throws IOException {
      if (value == null) {
        writer.nullValue();
        return;
      }
      writer.beginObject();
      writer.name("scope_type");
      scopeTypeAdapter.toJson(writer, value.scopeType);
      writer.name("name").value(value.name);
      writer.name("source_file").value(value.sourceFile);
      writer.name("start_line").value(value.startLine);
      writer.name("end_line").value(value.endLine);
      writer.name("has_injectible_lines").value(value.hasInjectibleLines);
      writer.name("injectible_lines");
      lineRangesAdapter.toJson(writer, value.injectibleLines);
      writer.name("language_specifics");
      languageSpecificsAdapter.toJson(writer, value.languageSpecifics);
      writer.name("symbols");
      symbolsAdapter.toJson(writer, value.symbols);
      writer.name("scopes");
      if (value.scopes == null) {
        writer.nullValue();
      } else {
        writer.beginArray();
        for (Scope scope : value.scopes) {
          toJson(writer, scope);
        }
        writer.endArray();
      }
      writer.endObject();
    }
  }
}
