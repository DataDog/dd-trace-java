package com.datadog.iast.model.json;

import static com.datadog.iast.model.ModelTestHelper.vulnerabilityType;
import static com.datadog.iast.model.json.VulnerabilityEncoding.MOSHI;
import static datadog.trace.api.config.IastConfig.IAST_REDACTION_ENABLED;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityBatch;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.model.json.EvidenceAdapter.RedactedValuePart;
import com.datadog.iast.model.json.EvidenceAdapter.StringValuePart;
import com.datadog.iast.model.json.EvidenceAdapter.TaintedValuePart;
import com.datadog.iast.model.json.EvidenceAdapter.ValuePart;
import com.squareup.moshi.FromJson;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import com.squareup.moshi.Moshi;
import com.squareup.moshi.ToJson;
import com.squareup.moshi.Types;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import org.json.JSONException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

@WithConfig(key = IAST_REDACTION_ENABLED, value = "true")
class EvidenceRedactionTest extends DDJavaSpecification {
  private static final Type SOURCE_LIST_TYPE = Types.newParameterizedType(List.class, Source.class);
  private static final Moshi TEST_MOSHI = new Moshi.Builder()
    .add(new TestVulnerabilityAdapter())
    .add(new TestSourceIndexAdapter())
    .add(new TestSourceTypeStringAdapter())
    .add(new TestRangeAdapter())
    .build();
  private static final JsonAdapter<List<Source>> SOURCES_PARSER =
      TEST_MOSHI.adapter(SOURCE_LIST_TYPE);
  private static final JsonAdapter<List<Vulnerability>> VULNERABILITIES_PARSER =
      TEST_MOSHI.adapter(Types.newParameterizedType(List.class, Vulnerability.class));
  private static final JsonAdapter<Map<String, String>> CONTEXT_PARSER =
      TEST_MOSHI.adapter(Types.newParameterizedType(Map.class, String.class, String.class));

  @ParameterizedTest(name = "test empty value parts {0}")
  @MethodSource("testEmptyValuePartsArguments")
  void testEmptyValueParts(String description, ValuePart part) throws IOException {
    // given:
    JsonWriter writer = mock(JsonWriter.class);
    AdapterFactory.Context ctx = new AdapterFactory.Context();
    // when:
    part.write(ctx, writer);
    // then:
    verifyNoInteractions(writer);
  }

  static Stream<Arguments> testEmptyValuePartsArguments() {
    return Stream.of(
        arguments("null string", new StringValuePart(null)),
        arguments("empty string", new StringValuePart("")),
        arguments("null redacted", new RedactedValuePart(null)),
        arguments(
            "null redacted tainted",
            new TaintedValuePart(sourceAdapterMock(), null, null, true, null)
        ),
        arguments(
            "null non redacted tainted",
            new TaintedValuePart(sourceAdapterMock(), null, null, false, null)
        )
    );
  }

  @ParameterizedTest(name = "test {0}")
  @MethodSource("testSuiteArguments")
  void testSuite(TestSuite suite) throws JSONException {
    // given:
    assumeFalse(suite.ignored, "Ignored test");
    Type type = suite.type == SuiteType.SOURCES ? SOURCE_LIST_TYPE : VulnerabilityBatch.class;
    JsonAdapter<Object> adapter = MOSHI.adapter(type);
    // when:
    String redacted = adapter.toJson(suite.input);
    // then:
    JSONAssert.assertEquals(suite.description, suite.expected, redacted, JSONCompareMode.LENIENT);
  }

  static Stream<TestSuite> testSuiteArguments() throws IOException {
    return readTestSuite("redaction/evidence-redaction-suite.yml").stream();
  }

  @ParameterizedTest(name = "test secure_marks {0}")
  @MethodSource("testSecureMarksArguments")
  void testSecureMarks(TestSuite suite) throws JSONException {
    // given:
    assumeFalse(suite.ignored, "Ignored test");
    JsonAdapter<VulnerabilityBatch> adapter = MOSHI.adapter(VulnerabilityBatch.class);
    // when:
    String redacted = adapter.toJson((VulnerabilityBatch) suite.input);
    // then:
    JSONAssert.assertEquals(
        suite.description,
        suite.expected,
        redacted,
        JSONCompareMode.NON_EXTENSIBLE
    );
  }

  static Stream<TestSuite> testSecureMarksArguments() throws IOException {
    return readTestSuite("redaction/evidence-redaction-suite-with-marks.yml").stream();
  }

  @SuppressWarnings("unchecked")
  private static JsonAdapter<Source> sourceAdapterMock() {
    return mock(JsonAdapter.class);
  }

  @SuppressWarnings("unchecked")
  private static List<TestSuite> readTestSuite(String fileName) throws IOException {
    Map<String, Object> tests;
    try (InputStream stream = ClassLoader.getSystemResourceAsStream(fileName)) {
      tests = (Map<String, Object>) new Load(LoadSettings.builder().build())
        .loadFromInputStream(stream);
    }
    Number version = (Number) tests.get("version");
    List<Map<String, Object>> items = (List<Map<String, Object>>) tests.get("suite");
    List<TestSuite> result = new ArrayList<>();
    for (Map<String, Object> item : items) {
      Map<String, List<String>> parameters = (Map<String, List<String>>) item.get("parameters");
      if (parameters != null && !parameters.isEmpty()) {
        for (Map<String, String> params : combine(new ArrayList<>(parameters.entrySet()))) {
          result.add(
              newTestSuite(
                  version,
                  (String) item.get("type"),
                  replaceAll((String) item.get("description"), params),
                  replaceAll((String) item.get("context"), params),
                  replaceAll((String) item.get("input"), params),
                  replaceAll((String) item.get("expected"), params)
              )
          );
        }
      } else {
        result.add(
            newTestSuite(
                version,
                (String) item.get("type"),
                (String) item.get("description"),
                (String) item.get("context"),
                (String) item.get("input"),
                (String) item.get("expected")
            )
        );
      }
    }
    return result;
  }

  private static TestSuite newTestSuite(
      Number version,
      String type,
      String description,
      String context,
      String input,
      String expected
  ) throws IOException {
    TestSuite suite = new TestSuite(version, SuiteType.valueOf(type), description, context);
    suite.expected = expected;
    if (suite.type == SuiteType.SOURCES) {
      suite.input = SOURCES_PARSER.fromJson(input);
    } else {
      try {
        VulnerabilityBatch batch = new VulnerabilityBatch();
        for (Vulnerability vulnerability : VULNERABILITIES_PARSER.fromJson(input)) {
          batch.add(vulnerability);
        }
        if (suite.context != null) {
          Map<String, String> evidenceContext = CONTEXT_PARSER.fromJson(suite.context);
          for (Vulnerability vulnerability : batch.getVulnerabilities()) {
            evidenceContext.forEach(vulnerability.getEvidence().getContext()::put);
          }
        }
        suite.input = batch;
      } catch (Exception ex) {
        suite.ignored = true;
        System.out.println("Failed to parse test " + ex.getMessage());
      }
    }
    return suite;
  }

  /**
   * Builds the cartesian product of all the parameter values, keeping the declaration order.
   */
  private static List<Map<String, String>> combine(List<Map.Entry<String, List<String>>> parameters) {
    List<Map<String, String>> result = new ArrayList<>();
    if (parameters.isEmpty()) {
      result.add(emptyMap());
      return result;
    }
    Map.Entry<String, List<String>> entry = parameters.get(0);
    List<Map<String, String>> combined = combine(parameters.subList(1, parameters.size()));
    for (String item : entry.getValue()) {
      for (Map<String, String> values : combined) {
        // insertion order defines the order in which placeholders are replaced
        Map<String, String> current = new LinkedHashMap<>();
        current.put(entry.getKey(), item);
        current.putAll(values);
        result.add(current);
      }
    }
    return result;
  }

  private static String replaceAll(String pattern, Map<String, String> parameters) {
    if (pattern == null) {
      return null;
    }
    String result = pattern;
    for (Map.Entry<String, String> entry : parameters.entrySet()) {
      result = result.replaceAll(
          Pattern.quote(entry.getKey()),
          Matcher.quoteReplacement(entry.getValue())
      );
    }
    return result;
  }

  private enum SuiteType {
    SOURCES,
    VULNERABILITIES
  }

  static final class TestSuite {
    final Number version;
    final SuiteType type;
    final String description;
    final String context;
    Object input;
    String expected;
    boolean ignored;

    TestSuite(Number version, SuiteType type, String description, String context) {
      this.version = version;
      this.type = type;
      this.description = description;
      this.context = context;
    }

    @Override
    public String toString() {
      return "IAST redaction test suite v" + version + ": " + description;
    }
  }

  static class TestVulnerabilityAdapter {
    @FromJson
    VulnerabilityType fromJson(@Nonnull JsonReader reader)
        throws IOException,
        ReflectiveOperationException {
      return vulnerabilityType(reader.nextString());
    }

    @ToJson
    void toJson(@Nonnull JsonWriter writer, @Nonnull VulnerabilityType type) {
      throw new UnsupportedOperationException();
    }
  }

  static class TestSourceIndexAdapter {
    @FromJson
    @SourceIndex
    Source fromJson(@Nonnull JsonReader reader, JsonAdapter<Source> adapter) throws IOException {
      return adapter.fromJson(reader);
    }

    @ToJson
    void toJson(@Nonnull JsonWriter writer, @Nonnull @SourceIndex Source type) {
      throw new UnsupportedOperationException();
    }
  }

  static class TestSourceTypeStringAdapter {
    @FromJson
    @SourceTypeString
    byte fromJson(@Nonnull JsonReader reader) throws IOException {
      String value = reader.nextString();
      int count = 0;
      for (Field field : SourceTypes.class.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers())) {
          count++;
        }
      }
      for (byte index = 0; index < count; index++) {
        if (value.equals(SourceTypes.toString(index))) {
          return index;
        }
      }
      return SourceTypes.NONE;
    }

    @ToJson
    void toJson(@Nonnull JsonWriter writer, @SourceTypeString byte type) {
      throw new UnsupportedOperationException();
    }
  }

  static class TestRangeAdapter {
    @FromJson
    Range fromJson(JsonReader reader, JsonAdapter<Source> adapter)
        throws IOException,
        ReflectiveOperationException {
      reader.beginObject();
      int start = -1;
      int length = -1;
      Source source = null;
      int mark = NOT_MARKED;
      while (reader.hasNext()) {
        switch (reader.nextName()) {
          case "start":
            start = reader.nextInt();
            break;
          case "length":
            length = reader.nextInt();
            break;
          case "source":
            source = adapter.fromJson(reader);
            break;
          case "secure_marks":
            mark = calculateMarks(reader);
            break;
          default:
            reader.skipValue();
            break;
        }
      }
      reader.endObject();
      Range range = new Range(start, length, source, mark);
      return range.isValid() ? range : null;
    }

    private static int calculateMarks(JsonReader reader)
        throws IOException,
        ReflectiveOperationException {
      int marks = 0;
      reader.beginArray();
      while (reader.hasNext()) {
        marks |= vulnerabilityType(reader.nextString()).mark();
      }
      reader.endArray();
      return marks;
    }

    @ToJson
    void toJson(@Nonnull JsonWriter writer, @Nonnull Range range) {
      throw new UnsupportedOperationException();
    }
  }
}
