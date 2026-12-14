package com.datadog.debugger.symbol;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datadog.debugger.util.MoshiHelper;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Moshi;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScopeTest {

  @Test
  void serializesFilterFieldsFirst() throws IOException {
    JsonAdapter<Scope> adapter = MoshiHelper.createMoshiSymbol().adapter(Scope.class);
    String json = adapter.toJson(sampleScope());

    assertEquals(
        "{\"scope_type\":\"CLASS\",\"name\":\"com.example.Foo\",\"source_file\":\"Foo.java\","
            + "\"start_line\":1,\"end_line\":20,\"has_injectible_lines\":false,"
            + "\"language_specifics\":{\"super_class\":\"Base\"},"
            + "\"scopes\":["
            + "{\"scope_type\":\"METHOD\",\"name\":\"bar\",\"source_file\":\"Foo.java\","
            + "\"start_line\":10,\"end_line\":14,\"has_injectible_lines\":true,"
            + "\"injectible_lines\":[{\"end\":14,\"start\":10}],"
            + "\"language_specifics\":{\"return_type\":\"int\"},"
            + "\"symbols\":["
            + "{\"line\":0,\"name\":\"x\",\"symbol_type\":\"ARG\",\"type\":\"int\"},"
            + "{\"language_specifics\":{\"access_modifiers\":[\"final\"]},\"line\":12,"
            + "\"name\":\"y\",\"symbol_type\":\"LOCAL\",\"type\":\"long\"}],"
            + "\"scopes\":["
            + "{\"scope_type\":\"LOCAL\",\"start_line\":12,\"end_line\":13,"
            + "\"has_injectible_lines\":false}]}]}",
        json);
    assertEquals(json, adapter.toJson(adapter.fromJson(json)));
  }

  @Test
  void writesSameFieldsAsReflectiveAdapter() throws IOException {
    // Moshi's reflective adapter writes every field of Scope, so a field that
    // ScopeAdapter doesn't write makes the two outputs differ.
    Scope scope = sampleScope();
    String reflective =
        new Moshi.Builder().build().adapter(Scope.class).serializeNulls().toJson(scope);
    String ordered =
        MoshiHelper.createMoshiSymbol().adapter(Scope.class).serializeNulls().toJson(scope);
    JsonAdapter<Map<String, Object>> generic = MoshiHelper.createGenericAdapter();
    assertEquals(generic.fromJson(reflective), generic.fromJson(ordered));
  }

  private static Scope sampleScope() {
    Scope local = Scope.builder(ScopeType.LOCAL, null /* sourceFile */, 12, 13).build();
    Scope method =
        Scope.builder(ScopeType.METHOD, "Foo.java", 10, 14)
            .name("bar")
            .hasInjectibleLines(true)
            .injectibleLines(singletonList(new Scope.LineRange(10, 14)))
            .languageSpecifics(new LanguageSpecifics.Builder().returnType("int").build())
            .symbols(
                asList(
                    new Symbol(SymbolType.ARG, "x", 0, "int", null /* languageSpecifics */),
                    new Symbol(
                        SymbolType.LOCAL,
                        "y",
                        12,
                        "long",
                        new LanguageSpecifics.Builder()
                            .addModifiers(singletonList("final"))
                            .build())))
            .scopes(singletonList(local))
            .build();
    return Scope.builder(ScopeType.CLASS, "Foo.java", 1, 20)
        .name("com.example.Foo")
        .languageSpecifics(new LanguageSpecifics.Builder().superClass("Base").build())
        .scopes(singletonList(method))
        .build();
  }
}
