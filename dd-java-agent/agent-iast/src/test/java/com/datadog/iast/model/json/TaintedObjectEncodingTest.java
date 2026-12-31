package com.datadog.iast.model.json;

import static com.datadog.iast.model.json.JsonAssertions.assertJsonResource;
import static datadog.trace.api.config.IastConfig.IAST_REDACTION_ENABLED;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_NAME;
import static datadog.trace.api.iast.SourceTypes.REQUEST_PARAMETER_VALUE;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static java.util.Arrays.asList;
import com.datadog.iast.model.Range;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.TaintedObject;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import java.io.IOException;
import java.util.List;
import org.json.JSONException;
import org.junit.jupiter.api.Test;

@WithConfig(key = IAST_REDACTION_ENABLED, value = "false")
class TaintedObjectEncodingTest extends DDJavaSpecification {
  @Test
  void testTaintedObject() throws IOException, JSONException {
    // given:
    TaintedObject value = taintedObject("test", REQUEST_PARAMETER_NAME, "key", "value");
    // when:
    String result = TaintedObjectEncoding.toJson(value);
    // then:
    assertJsonResource("tainted-object.json", result);
  }

  @Test
  void testTaintedObjectList() throws IOException, JSONException {
    // given:
    List<TaintedObject> value = asList(
        taintedObject("test1", REQUEST_PARAMETER_NAME, "key1", "value1"),
        taintedObject("test2", REQUEST_PARAMETER_VALUE, "key2", "value2")
    );
    // when:
    String result = TaintedObjectEncoding.toJson(value);
    // then:
    assertJsonResource("tainted-object-list.json", result);
  }

  private static TaintedObject taintedObject(
      String value,
      byte sourceType,
      String sourceName,
      String sourceValue
  ) {
    return new TaintedObject(
        value,
        new Range[] {
        new Range(0, value.length(), new Source(sourceType, sourceName, sourceValue), NOT_MARKED)
        }
    );
  }
}
