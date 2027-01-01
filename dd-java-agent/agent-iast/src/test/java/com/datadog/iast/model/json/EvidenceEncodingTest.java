package com.datadog.iast.model.json;

import static datadog.trace.api.config.IastConfig.IAST_REDACTION_ENABLED;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static datadog.trace.api.iast.VulnerabilityMarks.XSS_MARK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Moshi;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.skyscreamer.jsonassert.JSONAssert;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

@WithConfig(key = IAST_REDACTION_ENABLED, value = "false")
public class EvidenceEncodingTest extends DDJavaSpecification {
  private static final List<Source> SOURCES_SUITE = buildSourcesSuite();
  private JsonAdapter<Evidence> evidenceAdapter;

  @BeforeEach
  void setup() {
    AdapterFactory.Context context = new AdapterFactory.Context();
    for (int index = 0; index < SOURCES_SUITE.size(); index++) {
      Source source = SOURCES_SUITE.get(index);
      context.sources.add(source);
      context.sourceIndexMap.put(source, index);
    }
    AdapterFactory.Context.set(context);

    evidenceAdapter = new Moshi.Builder()
      .add(new SourceTypeAdapter())
      .add(new AdapterFactory())
      .build()
      .adapter(Evidence.class);
  }

  @AfterEach
  void cleanup() {
    AdapterFactory.Context.remove();
  }

  @TableTest({
      "scenario                | value                     | ranges                      "
      + "         | expected                                                               "
      + "                                               ",
      "null value, null ranges |                           |                             "
      + "         |                                                                        "
      + "                                               ",
      "null value, no ranges   |                           | []                          "
      + "         |                                                                        "
      + "                                               ",
      "no ranges               | Hello World               | []                          "
      + "         | '{\"value\": \"Hello World\"}'                                         "
      + "                                               ",
      "null ranges             | Hello World               |                             "
      + "         | '{\"value\": \"Hello World\"}'                                         "
      + "                                               ",
      "tainted prefix          | Hello World               | ['range(0, 5, 0)']          "
      + "         | '{\"valueParts\": [{\"value\": \"Hello\", \"source\": 0}, {\"value\": "
      + "\" World\"}]}'                                  ",
      "tainted suffix          | Hello World               | ['range(6, 5, 0)']          "
      + "         | '{\"valueParts\": [{\"value\": \"Hello \"}, {\"value\": \"World\", "
      + "\"source\": 0}]}'                                  ",
      "two tainted ranges      | Hello World               | ['range(0, 5, 0)', 'range(6,"
      + " 5, 1)'] | '{\"valueParts\": [{\"value\": \"Hello\", \"source\": 0}, {\"value\": "
      + "\" \"}, {\"value\": \"World\", \"source\": 1}]}'",
      "fully tainted           | Hello World               | ['range(0, 11, 0)']         "
      + "         | '{\"valueParts\": [{\"value\": \"Hello World\", \"source\": 0}]}'      "
      + "                                               ",
      "tainted middle          | Hello World               | ['range(5, 1, 0)']          "
      + "         | '{\"valueParts\": [{\"value\": \"Hello\"}, {\"value\": \" \", "
      + "\"source\": 0}, {\"value\": \"World\"}]}'               ",
      "range longer than value | java.lang.Object@1cb991da | ['range(0, Integer.MAX_"
      + "VALUE, 0)']   | '{\"valueParts\": [{\"value\": \"java.lang.Object@1cb991da\", "
      + "\"source\": 0}]}'                                       ",
      "secure marked range     | Hello World               | ['range(6, 5, 0, XSS_MARK)']"
      + "         | '{\"valueParts\": [{\"value\": \"Hello \"}, {\"value\": \"World\", "
      + "\"source\": 0, \"secure_marks\": [XSS]}]}'         "
  })
  void testBuildTaintedEvidence(String value, List<Range> ranges, String expected)
      throws JSONException {
    // when:
    Evidence evidence = new Evidence(value, ranges == null ? null : ranges.toArray(new Range[0]));
    String json = evidenceAdapter.toJson(evidence);
    // then:
    if (expected == null) {
      // Moshi encodes a null evidence as the JSON null literal. The Spock original checked
      // `json == null` inside an if block, which Spock does not treat as an implicit assertion.
      assertEquals("null", json);
    } else {
      JSONAssert.assertEquals(expected, json, true);
    }
  }

  /**
   * Converts {@code range(start, length, sourceIndex[, XSS_MARK])} cells to a {@link Range} using a
   * source of {@link #SOURCES_SUITE}.
   */
  @TypeConverter
  public static Range toRange(String cell) {
    String trimmed = cell.trim();
    assertTrue(trimmed.startsWith("range(") && trimmed.endsWith(")"), cell);
    String[] args = trimmed.substring("range(".length(), trimmed.length() - 1).split(",");
    int start = Integer.parseInt(args[0].trim());
    String lengthArg = args[1].trim();
    int length =
        "Integer.MAX_VALUE".equals(lengthArg) ? Integer.MAX_VALUE : Integer.parseInt(lengthArg);
    Source source = SOURCES_SUITE.get(Integer.parseInt(args[2].trim()));
    int mark = NOT_MARKED;
    if (args.length > 3) {
      assertEquals("XSS_MARK", args[3].trim(), cell);
      mark = XSS_MARK;
    }
    return new Range(start, length, source, mark);
  }

  private static List<Source> buildSourcesSuite() {
    List<Source> sources = new ArrayList<>();
    for (int index = 0; index <= 2; index++) {
      sources.add(new Source((byte) index, "name" + index, "value" + index));
    }
    return sources;
  }
}
