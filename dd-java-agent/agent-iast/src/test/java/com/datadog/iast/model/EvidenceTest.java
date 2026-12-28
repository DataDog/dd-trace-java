package com.datadog.iast.model;

import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datadog.iast.model.json.VulnerabilityEncoding;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class EvidenceTest extends DDJavaSpecification {

  @Test
  void testMaxSizeInTheContext() {
    // given:
    int maxSize = 8;
    Evidence.Context context = new Evidence.Context(maxSize);

    // when:
    int failed = 0;
    for (int index = 0; index <= 7; index++) {
      if (!context.put(Integer.toString(index), null)) {
        failed++;
      }
    }

    // then:
    assertEquals(0, failed);

    // when:
    boolean newPut = context.put("8", null);

    // then:
    assertFalse(newPut);

    // when:
    boolean override = context.put("7", "another");

    // then:
    assertTrue(override);
  }

  @Test
  void testThatEvidencesAreConsolidatedPreventingTheGcFromClearingData() throws JSONException {
    // given:
    String name = "Hello world!";
    Reference<?> ref = new WeakReference<>(name);

    // when:
    Source source = new Source(SourceTypes.REQUEST_PARAMETER_NAME, ref, "a random value");
    VulnerabilityBatch batch = vulnBatchForSource(source);

    // then:
    assertEquals(name, source.getName());
    assertEquals(name, firstSourceName(VulnerabilityEncoding.toJson(batch)));

    // when:
    ref.clear();

    // then:
    assertEquals(Source.GARBAGE_COLLECTED_REF, source.getName());
    assertEquals(name, firstSourceName(VulnerabilityEncoding.toJson(batch)));
  }

  private static String firstSourceName(String json) throws JSONException {
    return new JSONObject(json).getJSONArray("sources").getJSONObject(0).getString("name");
  }

  private static VulnerabilityBatch vulnBatchForSource(Source source) {
    Location location =
        Location.forClassAndMethodAndLine(EvidenceTest.class.getName(), "vulnBatchForSource", 69);
    Evidence evidence = new Evidence("test", new Range[] {new Range(0, 4, source, NOT_MARKED)});
    Vulnerability vuln = new Vulnerability(VulnerabilityType.INSECURE_COOKIE, location, evidence);
    VulnerabilityBatch batch = new VulnerabilityBatch();
    batch.add(vuln);
    return batch;
  }
}
