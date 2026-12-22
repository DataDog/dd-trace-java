package datadog.trace.instrumentation.spark;

import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_JOB_NAME;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_JOB_NAMESPACE;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_PARENT_RUN_ID;
import static datadog.trace.instrumentation.spark.OpenlineageParentContext.OPENLINEAGE_ROOT_PARENT_RUN_ID;
import static datadog.trace.instrumentation.spark.SparkTestEvents.applicationStart;
import static datadog.trace.instrumentation.spark.SparkTestEvents.jobStart;
import static datadog.trace.instrumentation.spark.SparkTestEvents.jobSucceeded;
import static datadog.trace.instrumentation.spark.SparkTestSpans.allReportedSpans;
import static datadog.trace.instrumentation.spark.SparkTestSpans.onlySpan;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Properties;
import java.util.function.BiConsumer;
import org.apache.spark.SparkConf;
import org.junit.jupiter.api.Test;

/**
 * An OpenLineage parent with the four keys the trace ID needs, but without the root parent's job
 * namespace and name.
 */
@WithConfig(key = DATA_JOBS_ENABLED, value = "true")
class OpenlineageParentWithoutRootNamesTest extends AbstractInstrumentationTest {
  private static final String PARENT_RUN_ID = "ad3b6baa-8d88-3b38-8dbe-f06232249a84";
  private static final String ROOT_PARENT_RUN_ID = "01964820-5280-7674-b04e-82fbed085f39";

  @Test
  void bothSourcesParseTheParentWithoutTheRootNames() {
    SparkConf conf = new SparkConf(false);
    Properties props = new Properties();
    setFourKeys(conf::set);
    setFourKeys(props::setProperty);

    for (OpenlineageParentContext context :
        new OpenlineageParentContext[] {
          OpenlineageParentContext.from(conf).get(), OpenlineageParentContext.from(props).get()
        }) {
      assertEquals(PARENT_RUN_ID, context.getParentRunId());
      assertEquals(ROOT_PARENT_RUN_ID, context.getRootParentRunId());
      assertNull(context.getRootParentJobNamespace());
      assertNull(context.getRootParentJobName());
      // The trace ID that the same root parent run ID gives with all six keys
      assertEquals("13959090542865903119", context.getTraceId().toString());
    }
  }

  @Test
  void theApplicationIsAChildOfTheParent() throws Exception {
    TestSparkListener listener = batchListener();
    runOneJob(listener);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    OpenlineageParentContext parent = OpenlineageParentContext.from(batchConf()).get();
    assertEquals(parent.getTraceId(), app.getTraceId());
    assertEquals(parent.getSpanId(), app.getParentId());
    assertEquals(PARENT_RUN_ID, app.getTag("openlineage_parent_run_id"));
    assertNull(app.getTag("openlineage_root_parent_job_name"));
  }

  @Test
  void withSpanLinksTheIncompleteParentIsNotLinked() throws Exception {
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true");
    TestSparkListener listener = batchListener();
    runOneJob(listener);

    DDSpan app = onlySpan(allReportedSpans(writer), "spark.application");
    OpenlineageParentContext parent = OpenlineageParentContext.from(batchConf()).get();
    assertEquals(0, app.getParentId());
    assertNotEquals(parent.getTraceId(), app.getTraceId());
    assertTrue(app.getLinks().isEmpty());
    assertNull(app.getTag("openlineage_parent_run_id"));
  }

  private void runOneJob(TestSparkListener listener) throws Exception {
    listener.onApplicationStart(applicationStart("batch-app"));
    listener.onJobStart(jobStart(1, 3_000, new Properties()));
    listener.onJobEnd(jobSucceeded(1, 4_000));
    listener.finishApplication(5_000, null, 0, null);
    writer.waitForTraces(1);
  }

  private static TestSparkListener batchListener() {
    return new TestSparkListener(batchConf(), SystemTimeSource.INSTANCE);
  }

  private static SparkConf batchConf() {
    // `false`: do not load spark.* system properties
    SparkConf conf = new SparkConf(false);
    setFourKeys(conf::set);
    return conf;
  }

  private static void setFourKeys(BiConsumer<String, String> set) {
    set.accept(OPENLINEAGE_PARENT_JOB_NAMESPACE, "default");
    set.accept(OPENLINEAGE_PARENT_JOB_NAME, "dag-push-to-s3-spark.upload_to_s3");
    set.accept(OPENLINEAGE_PARENT_RUN_ID, PARENT_RUN_ID);
    set.accept(OPENLINEAGE_ROOT_PARENT_RUN_ID, ROOT_PARENT_RUN_ID);
  }
}
