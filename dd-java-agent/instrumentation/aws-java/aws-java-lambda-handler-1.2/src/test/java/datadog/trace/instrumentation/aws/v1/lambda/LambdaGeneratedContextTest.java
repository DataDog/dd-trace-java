package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.instrumentation.aws.v1.lambda.LambdaEventData.json;
import static datadog.trace.instrumentation.aws.v1.lambda.LambdaEventData.object;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class LambdaGeneratedContextTest {
  private static final String EXECUTION =
      "arn:aws:states:us-east-1:425362996713:execution:agocsTestSF:bc9f281c-3daa-4e5a-9a60-471a3810bf44";
  private static final String STEP =
      "{\"Execution\":{\"Id\":\""
          + EXECUTION
          + "\",\"RedriveCount\":0},\"State\":{\"Name\":\"agocsTest1\",\"EnteredTime\":\"2024-07-30T19:55:53.018Z\",\"RetryCount\":0}}";

  @TableTest({
    "Scenario             | High bits | Sampled | Priority",
    "Datadog keep         | 00000000  | 1       | '1'     ",
    "Datadog drop         | 00000000  | 0       | '0'     ",
    "Datadog no decision  | 00000000  | ''      |         ",
    "AWS keep             | 112fbf17  | 1       | '1'     ",
    "AWS drop is not ours | 112fbf17  | 0       |         ",
    "AWS no decision      | 112fbf17  | ''      |         ",
    "unrecognized         | 112fbf17  | ?       |         "
  })
  void xrayPreservesSamplingOwnershipAndUnsignedIds(
      String highBits, String sampled, String priority) {
    Map<String, String> context =
        LambdaGeneratedContext.xray(
            "Root=1-68029e8a-"
                + highBits
                + "ffffffffffffffff;Parent=ffffffffffffffff"
                + (sampled.isEmpty() ? "" : ";Sampled=" + sampled));
    assertEquals("18446744073709551615", context.get("x-datadog-trace-id"));
    assertEquals("18446744073709551615", context.get("x-datadog-parent-id"));
    assertEquals(priority, context.get("x-datadog-sampling-priority"));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "Root=malformed;Parent=0",
        "Root=1-68029e8a-000000000000000000000000;Parent=ffffffffffffffff",
        "Root=1-68029e8a-00000000ffffffffffffffff;Parent=0000000000000000",
        "Parent=ffffffffffffffff;Root=1-68029e8a-00000000ffffffffffffffff",
        "Root=1-68029e8a-00000000fffffffffffffffg;Parent=ffffffffffffffff"
      })
  void malformedXrayDoesNotGenerateContext(String header) {
    assertNull(LambdaGeneratedContext.xray(header));
  }

  @Test
  void firstCompleteXrayContextWins() {
    Map<String, String> context =
        LambdaGeneratedContext.xray(
            "Root=1-68029e8a-00000000000000000000002a;Parent=0000000000000007;Sampled=1;Parent=0000000000000008");
    assertEquals("7", context.get("x-datadog-parent-id"));
  }

  @TableTest({
    "Scenario       | Prefix                        | Suffix",
    "direct         | ''                            | ''    ",
    "legacy         | '{\"Payload\":'               | '}'   ",
    "JSONata        | '{\"_datadog\":'              | '}'   ",
    "legacy JSONata | '{\"Payload\":{\"_datadog\":' | '}}'  "
  })
  void stepFunctionsMatchesBottlecapHashVector(String prefix, String suffix) {
    LambdaTrigger trigger =
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap()).extract(prefix + STEP + suffix);
    // Bottlecap's step_function_event.json vector, independent of the Java hash implementation.
    assertEquals("5744042798732701615", trigger.generatedContext.get("x-datadog-trace-id"));
    assertEquals("2902498116043018663", trigger.generatedContext.get("x-datadog-parent-id"));
    assertEquals("_dd.p.tid=1914fe7789eb32be", trigger.generatedContext.get("x-datadog-tags"));
    assertEquals("states", trigger.generatedContext.get("x-datadog-origin"));
    assertEquals("1", trigger.generatedContext.get("x-datadog-sampling-priority"));
    assertNull(trigger.name);
  }

  @Test
  void nestedExecutionUsesRootTraceWhileRetryAndRedriveChangeTheParent() {
    Map<String, Object> event = json(STEP);
    Map<String, String> original = LambdaGeneratedContext.stepFunctions(event).generatedContext;
    event.put("RootExecutionId", "root");
    Map<String, String> nested = LambdaGeneratedContext.stepFunctions(event).generatedContext;
    assertNotEquals(original.get("x-datadog-trace-id"), nested.get("x-datadog-trace-id"));
    assertEquals(original.get("x-datadog-parent-id"), nested.get("x-datadog-parent-id"));
    object(event.get("State")).put("RetryCount", 1);
    assertNotEquals(
        nested.get("x-datadog-parent-id"),
        LambdaGeneratedContext.stepFunctions(event).generatedContext.get("x-datadog-parent-id"));
    object(event.get("State")).put("RetryCount", 0);
    object(event.get("Execution")).put("RedriveCount", 1);
    assertNotEquals(
        nested.get("x-datadog-parent-id"),
        LambdaGeneratedContext.stepFunctions(event).generatedContext.get("x-datadog-parent-id"));
  }

  @TableTest({
    "Scenario   | TraceId | Tags                      ",
    "both null  |         |                           ",
    "trace null |         | _dd.p.tid=abcdef1234567890",
    "tags null  | 42      |                           "
  })
  void nullOptionalFieldsUseTheRootExecution(String traceId, String tags) {
    Map<String, Object> event = json(STEP);
    event.put("RootExecutionId", "root");
    Map<String, String> expected = LambdaGeneratedContext.stepFunctions(event).generatedContext;
    event.put("x-datadog-trace-id", traceId);
    event.put("x-datadog-tags", tags);
    assertEquals(expected, LambdaGeneratedContext.stepFunctions(event).generatedContext);
  }

  @Test
  void lambdaRootContextPreservesExistingTraceAndPropagationTags() {
    Map<String, Object> event = json(STEP);
    event.put("x-datadog-trace-id", "18446744073709551615");
    event.put("x-datadog-tags", "_dd.p.tid=abcdef1234567890,_dd.p.dm=-0");
    Map<String, String> context = LambdaGeneratedContext.stepFunctions(event).generatedContext;
    assertEquals("18446744073709551615", context.get("x-datadog-trace-id"));
    assertEquals("_dd.p.tid=abcdef1234567890,_dd.p.dm=-0", context.get("x-datadog-tags"));
    event.put("x-datadog-trace-id", "invalid");
    assertEquals(
        "5744042798732701615",
        LambdaGeneratedContext.stepFunctions(event).generatedContext.get("x-datadog-trace-id"));
  }
}
