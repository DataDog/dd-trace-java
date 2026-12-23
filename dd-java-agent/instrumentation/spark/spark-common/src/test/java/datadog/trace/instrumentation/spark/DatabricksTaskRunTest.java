package datadog.trace.instrumentation.spark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import datadog.trace.api.DDTraceId;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class DatabricksTaskRunTest {

  @Test
  void keysWithSameFieldsAreEqual() {
    DatabricksTaskRunKey a = new DatabricksTaskRunKey("1", "2", 1, "3", null);
    DatabricksTaskRunKey b = new DatabricksTaskRunKey("1", "2", 1, "3", null);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());

    DatabricksTaskRunKey c = new DatabricksTaskRunKey("1", null, 0, "3", null);
    DatabricksTaskRunKey d = new DatabricksTaskRunKey("1", null, 0, "3", null);
    assertEquals(c, d);
    assertEquals(c.hashCode(), d.hashCode());
    assertNotEquals(a, c);
  }

  @Test
  void keysDifferByAttemptOrTaskRunId() {
    DatabricksTaskRunKey base = new DatabricksTaskRunKey("1", "2", 0, "3", null);
    assertNotEquals(base, new DatabricksTaskRunKey("1", "2", 1, "3", null));
    assertNotEquals(base, new DatabricksTaskRunKey("1", "2", 0, "4", null));
  }

  @Test
  void injectedParentDoesNotChangeRunIdentity() {
    DatabricksTaskRunKey plain = new DatabricksTaskRunKey("1", "2", 0, "3", null);
    DatabricksTaskRunKey injected =
        new DatabricksTaskRunKey("1", "2", 0, "3", new DatabricksParentContext("4", "5", "6", 0));
    DatabricksTaskRunKey otherParent =
        new DatabricksTaskRunKey("1", "2", 0, "3", new DatabricksParentContext("7", "8", "9", 0));
    assertEquals(plain, injected);
    assertEquals(injected, otherParent);
    assertEquals(plain.hashCode(), injected.hashCode());
    assertEquals(injected.hashCode(), otherParent.hashCode());
  }

  @Test
  void toParentContextMatchesDirectConstruction() {
    DatabricksParentContext fromKey =
        new DatabricksTaskRunKey("1234", "5678", 0, "9012", null).toParentContext();
    DatabricksParentContext direct = new DatabricksParentContext("1234", "5678", "9012", 0);
    assertEquals(direct.getTraceId(), fromKey.getTraceId());
    assertEquals(direct.getSpanId(), fromKey.getSpanId());
    assertEquals(DDTraceId.from("8944764253919609482"), fromKey.getTraceId());
    assertEquals(Long.parseUnsignedLong("15104224823446433673"), fromKey.getSpanId());
  }

  @Test
  void activityBoundsOnlyWiden() {
    DatabricksTaskRun run = newRun(1000);
    run.touch(2000);
    run.touch(1500);
    assertEquals(2000, run.lastActivityMs());
    run.extendStart(500);
    run.extendStart(800);
    assertEquals(500, run.firstActivityMs());
    assertEquals(2000, run.lastActivityMs());
  }

  @Test
  void spanContextCarriesGivenIds() {
    DatabricksTaskRun run = newRun(1000);
    assertEquals(DDTraceId.from(42), run.spanContext.getTraceId());
    assertEquals(77L, run.spanContext.getSpanId());
    assertEquals(DDTraceId.from(42), run.traceId());
    assertEquals(77L, run.spanId());
    assertEquals(1000, run.firstActivityMs());
    assertEquals(1000, run.lastActivityMs());
  }

  @Test
  void firstInjectedContextWinsWithoutChangingSpanIds() {
    DatabricksTaskRun run = newRun(1000);
    DatabricksParentContext first = new DatabricksParentContext("4", "5", "6", 0);
    Properties firstProperties = new Properties();
    firstProperties.setProperty("spark.datadog.tags.notebook_path", "/first");
    run.adoptInjectedParent(first, firstProperties);
    run.adoptInjectedParent(new DatabricksParentContext("7", "8", "9", 0), new Properties());

    assertEquals(first.getTraceId(), run.linkContext().getTraceId());
    assertEquals(first.getSpanId(), run.linkContext().getSpanId());
    assertEquals(first, run.injectedParent());
    assertEquals(
        "/first", run.applicationProperties().getProperty("spark.datadog.tags.notebook_path"));
    assertEquals(DDTraceId.from(42), run.spanContext.getTraceId());
    assertEquals(77L, run.spanContext.getSpanId());
  }

  @Test
  void oneArgContextKeepsZeroSpanId() {
    assertEquals(0L, new PredeterminedTraceIdContext(DDTraceId.from(42)).getSpanId());
  }

  private static DatabricksTaskRun newRun(long firstActivityMs) {
    DatabricksTaskRunKey key = new DatabricksTaskRunKey("1234", "5678", 0, "9012", null);
    return new DatabricksTaskRun(
        key, key.toParentContext(), DDTraceId.from(42), 77L, new Properties(), firstActivityMs, 2);
  }
}
