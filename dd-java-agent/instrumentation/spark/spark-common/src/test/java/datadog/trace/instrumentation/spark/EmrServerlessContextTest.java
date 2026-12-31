package datadog.trace.instrumentation.spark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mockStatic;
import datadog.trace.api.DDSpanId;
import datadog.trace.config.inversion.ConfigHelper;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.spark.SparkConf;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class EmrServerlessContextTest {
  private static final String ACCOUNT = "SERVERLESS_EMR_CUSTOMER_ACCOUNT_ID";
  private static final String REGION = "AWS_REGION";
  private static final String APPLICATION = "SERVERLESS_EMR_VIRTUAL_CLUSTER_ID";
  private static final String JOB = "SERVERLESS_EMR_JOB_ID";
  private static final String ATTEMPT = "SERVERLESS_EMR_ATTEMPT_ID";

  private static Map<String, String> environment() {
    Map<String, String> env = new HashMap<>();
    env.put(ACCOUNT, "149007321863");
    env.put(REGION, "us-east-1");
    env.put(APPLICATION, "00gaq94g4eo5rc09");
    env.put(JOB, "00gaq97sidsnb00b");
    env.put(ATTEMPT, "1");
    return env;
  }

  private static Optional<EmrServerlessContext> context(
      Map<String, String> env,
      String master,
      String appId
  ) {
    try (MockedStatic<ConfigHelper> config = mockStatic(ConfigHelper.class)) {
      env.forEach((key, value) -> config.when(() -> ConfigHelper.env(key)).thenReturn(value));
      SparkConf conf = new SparkConf(false);
      if (master != null) {
        conf.set("spark.master", master);
      }
      return EmrServerlessContext.from(conf, appId);
    }
  }

  private static EmrServerlessContext context(Map<String, String> env) {
    return context(env, "custom:emr-serverless", env.get(JOB)).get();
  }

  @Test
  void matchesIndependentPythonIdsAboveSignedLongRange() {
    EmrServerlessContext context = context(environment());

    assertEquals("17919456064514562730", context.getTraceId().toString());
    assertEquals("11179190246913320213", DDSpanId.toString(context.getSpanId()));
    assertEquals("149007321863", context.getAccountId());
    assertEquals("us-east-1", context.getRegion());
    assertEquals("00gaq94g4eo5rc09", context.getApplicationId());
    assertEquals("00gaq97sidsnb00b", context.getJobRunId());
    assertEquals("1", context.getAttempt());
  }

  @Test
  void matchesIndependentPythonAttemptTwoIds() {
    Map<String, String> env = environment();
    env.put(ATTEMPT, "2");
    EmrServerlessContext context = context(env);

    assertEquals("5422150067919313179", context.getTraceId().toString());
    assertEquals("7962063396778930899", DDSpanId.toString(context.getSpanId()));
  }

  @Test
  void separatesEveryIdentityComponent() {
    EmrServerlessContext original = context(environment());
    String[][] changes = {
        {ACCOUNT, "149007321864"},
        {REGION, "us-west-2"},
        {APPLICATION, "00gaq94g4eo5rc08"},
        {JOB, "00gaq97sidsnb00c"},
        {ATTEMPT, "2"}
    };
    for (String[] change : changes) {
      Map<String, String> env = environment();
      env.put(change[0], change[1]);
      EmrServerlessContext changed = context(env);
      assertNotEquals(original.getTraceId(), changed.getTraceId(), change[0]);
      assertNotEquals(original.getSpanId(), changed.getSpanId(), change[0]);
    }
  }

  @Test
  void rejectsMissingIdentityComponents() {
    for (String key : environment().keySet()) {
      Map<String, String> env = environment();
      env.remove(key);
      assertFalse(context(env, "custom:emr-serverless", "00gaq97sidsnb00b").isPresent(), key);
    }
  }

  @Test
  void rejectsMalformedAndNoncanonicalIdentity() {
    String[][] changes = {
        {ACCOUNT, "14900732186"},
        {ACCOUNT, "149007321863:extra"},
        {REGION, "us:east:1"},
        {APPLICATION, "00GAQ94G4EO5RC09"},
        {JOB, "00gaq97sidsnb00b:extra"},
        {ATTEMPT, "0"},
        {ATTEMPT, "01"},
        {ATTEMPT, "-1"},
        {ATTEMPT, "+1"},
        {ATTEMPT, "1 "},
        {ATTEMPT, ""}
    };
    for (String[] change : changes) {
      Map<String, String> env = environment();
      env.put(change[0], change[1]);
      assertFalse(
          context(env, "custom:emr-serverless", env.get(JOB)).isPresent(),
          change[0] + "=" + change[1]
      );
    }
  }

  @Test
  void rejectsDifferentSparkApplicationId() {
    assertFalse(context(environment(), "custom:emr-serverless", "anotherjob").isPresent());
    assertFalse(context(environment(), "custom:emr-serverless", null).isPresent());
  }

  @Test
  void ignoresOtherSparkRuntimesEvenWithCompleteEnvironment() {
    for (String master : new String[] {null, "local", "yarn", "spark://host:7077"}) {
      assertFalse(context(environment(), master, "00gaq97sidsnb00b").isPresent());
    }
  }
}
