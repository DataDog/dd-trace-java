package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.json.JsonMapper.toJson;
import static datadog.trace.instrumentation.aws.v1.lambda.LambdaEventData.json;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class LambdaEventCarriersTest {
  private static LambdaTrigger extract(String event) {
    return new LambdaTriggerExtractor("us-east-1", "function", emptyMap()).extract(event);
  }

  @Test
  void albUsesSingleValueHeadersBeforeMultiValueHeaders() {
    Map<String, Object> event =
        json("{\"requestContext\":{\"elb\":{\"targetGroupArn\":\"arn:elb\"}}}");
    event.put("headers", singletonMap("TraceParent", "single"));
    event.put(
        "multiValueHeaders",
        singletonMap("TraceParent", java.util.Arrays.asList("first", "second")));
    LambdaTrigger trigger =
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap()).extract(event);
    assertEquals("single", trigger.carrier.get("traceparent"));
    assertNull(trigger.name);
    assertTrue(trigger.async);
    event.remove("headers");
    assertEquals(
        "first",
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap())
            .extract(event)
            .carrier
            .get("traceparent"));
  }

  @TableTest({
    "Scenario  | Region         | Partition ",
    "standard  | us-east-1      | aws       ",
    "China     | cn-north-1     | aws-cn    ",
    "GovCloud  | us-gov-west-1  | aws-us-gov",
    "ISO       | us-iso-east-1  | aws-iso   ",
    "ISO B     | us-isob-east-1 | aws-iso-b ",
    "ISO E     | eu-isoe-west-1 | aws-iso-e ",
    "ISO F     | us-isof-east-1 | aws-iso-f ",
    "sovereign | eusc-de-east-1 | aws-eusc  "
  })
  void functionUrlUsesRegionalPartition(String region, String partition) {
    LambdaTrigger trigger =
        new LambdaTriggerExtractor(region, "function", emptyMap())
            .extract(
                "{\"requestContext\":{\"domainName\":\"id.lambda-url.example\",\"accountId\":\"123\",\"http\":{\"method\":\"GET\",\"path\":\"/\"}}}");
    assertEquals(
        "arn:" + partition + ":lambda:" + region + ":123:url:function",
        trigger.tags.get("function_trigger.event_source_arn"));
    assertEquals("aws.lambda.url", trigger.name);
  }

  @TableTest({
    "Scenario | Version | Namespace | Operation     ",
    "REST     | 1       | restapis  | aws.apigateway",
    "HTTP API | 2       | apis      | aws.httpapi   "
  })
  void apiGatewayUsesItsOwnArnNamespace(int version, String namespace, String operation) {
    String event =
        version == 1
            ? "{\"httpMethod\":\"GET\",\"resource\":\"/users/{id}\",\"requestContext\":{\"httpMethod\":\"GET\",\"path\":\"/users/42\",\"stage\":\"test\",\"apiId\":\"api\",\"domainName\":\"example.com\"}}"
            : "{\"version\":\"2.0\",\"rawQueryString\":\"\",\"requestContext\":{\"http\":{\"method\":\"GET\",\"path\":\"/users/42\"},\"stage\":\"test\",\"apiId\":\"api\",\"domainName\":\"example.com\"}}";
    LambdaTrigger trigger = extract(event);
    String apiArn = "arn:aws:apigateway:us-east-1::/" + namespace + "/api";
    assertEquals(apiArn + "/stages/test", trigger.tags.get("function_trigger.event_source_arn"));
    assertEquals(apiArn, trigger.meta.get("dd_resource_key"));
    assertEquals(operation, trigger.name);
    assertEquals("GET /users/{user_id}", trigger.resource);
  }

  @Test
  void webSocketIsAsyncAndHasAnHttpApiArn() {
    LambdaTrigger trigger =
        extract(
            "{\"requestContext\":{\"messageDirection\":\"IN\",\"routeKey\":\"$connect\",\"apiId\":\"api\",\"stage\":\"test\"},\"headers\":{\"TraceParent\":\"parent\"}}");
    assertTrue(trigger.async);
    assertEquals("parent", trigger.carrier.get("traceparent"));
    assertEquals(
        "arn:aws:apigateway:us-east-1::/apis/api/stages/test",
        trigger.tags.get("function_trigger.event_source_arn"));
  }

  @TableTest({
    "Scenario    | Path                                        | Expected        ",
    "number      | /users/42                                   | /users/{user_id}",
    "root number | /42                                         | /{id}           ",
    "already set | /users/{key}                                | /users/{key}    ",
    "UUID        | /items/123e4567-e89b-12d3-a456-426614174000 | /items/{item_id}",
    "ULID        | /items/01ARZ3NDEKTSV4RRFFQ69G5FAV           | /items/{item_id}",
    "literal     | /users/current                              | /users/current  "
  })
  void resourceNamesFollowBottlecapParameterization(String path, String expected) {
    assertEquals(expected, LambdaHttpEvents.parameterize(path));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "null",
        "[]",
        "{",
        "{} {}",
        "{\"x\":1,}",
        "{\"records\":null}",
        "{\"Records\":[]}"
      })
  void unsupportedOrMalformedEventsHaveNoCarrier(String event) {
    LambdaTrigger trigger = extract(event);
    assertNull(trigger.name);
    assertTrue(trigger.carrier.isEmpty());
    assertNull(trigger.generatedContext);
    assertTrue(trigger.tags.isEmpty());
  }

  @Test
  void rejectsExcessiveNestingBeforeReadingTheEvent() {
    String nested = "0";
    for (int i = 0; i < 127; i++) {
      nested = "[" + nested + "]";
    }
    String event =
        "{\"detail-type\":\"event\",\"source\":\"custom\",\"detail\":{\"_datadog\":{\"traceparent\":\"parent\"}},\"extra\":"
            + nested
            + "}";
    assertTrue(extract(event).carrier.isEmpty());
    assertFalse(json(event.substring(0, event.indexOf(",\"extra\"")) + "}").isEmpty());
  }

  @Test
  void eventBridgeFiltersScheduledEventsAndUsesServiceMapping() {
    String event =
        "{\"detail-type\":\"custom\",\"source\":\"source\",\"detail\":{\"_datadog\":{\"TraceParent\":\"parent\",\"x-datadog-resource-name\":\"resource\"}}}";
    Map<String, String> mapping = new LinkedHashMap<>();
    mapping.put("resource", "specific");
    mapping.put("lambda_eventbridge", "generic");
    LambdaTrigger trigger = new LambdaTriggerExtractor("us-east-1", "fn", mapping).extract(event);
    assertEquals("parent", trigger.carrier.get("traceparent"));
    assertEquals("specific", trigger.service);
    assertEquals("async", trigger.meta.get("_inferred_span.synchronicity"));
    mapping.remove("resource");
    assertEquals(
        "generic", new LambdaTriggerExtractor("us-east-1", "fn", mapping).extract(event).service);
    assertNull(extract(event.replace("\"source\":\"source\"", "\"source\":\"aws.events\"")).name);
  }

  @Test
  void unrelatedRecordsFieldDoesNotHideJsonataStepFunctionsContext() {
    LambdaTrigger trigger =
        extract(
            "{\"records\":[],\"_datadog\":{\"Execution\":{\"Id\":\"execution\",\"RedriveCount\":0},"
                + "\"State\":{\"Name\":\"step\",\"EnteredTime\":\"now\",\"RetryCount\":0}}}");
    assertNotNull(trigger.generatedContext);
    assertEquals("states", trigger.tags.get("function_trigger.event_source"));
    assertNull(trigger.name);
  }

  @Test
  void sqsWinsOverStepFunctionsAndDoesNotMutateTheEvent() {
    Map<String, Object> event =
        json(
            "{\"Records\":[{\"eventSource\":\"aws:sqs\",\"eventSourceARN\":\"arn:aws:sqs:us-east-1:123:queue\"}],\"Execution\":{\"Id\":\"execution\"},\"State\":{\"Name\":\"step\",\"EnteredTime\":\"now\"}}");
    String before = toJson(event);
    LambdaTrigger trigger =
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap()).extract(event);
    assertEquals("aws.sqs", trigger.name);
    assertEquals(before, toJson(event));
    assertNotNull(trigger.tags.get("function_trigger.event_source_arn"));
  }
}
