package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.json.JsonMapper.toJson;
import static datadog.trace.instrumentation.aws.v1.lambda.LambdaEventData.json;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class LambdaMessagingCarriersTest {
  private static final String CARRIER =
      "{\"x-datadog-trace-id\":\"42\",\"x-datadog-parent-id\":\"7\"}";

  private static LambdaTrigger extract(String event) {
    return new LambdaTriggerExtractor("us-east-1", "function", emptyMap()).extract(event);
  }

  @TableTest({
    "Scenario      | Type          | Binary",
    "string        | String        | false ",
    "custom string | String.custom | false ",
    "binary        | Binary        | true  ",
    "custom binary | Binary.custom | true  "
  })
  void sqsStringAndBinaryAttributesHaveTheSameCarrier(String type, boolean binary) {
    String attribute =
        "{\"dataType\":"
            + toJson(type)
            + ",\""
            + (binary ? "binaryValue" : "stringValue")
            + "\":"
            + toJson(binary ? encode(CARRIER) : CARRIER)
            + "}";
    LambdaTrigger trigger = extract(sqs(attribute, ""));
    assertEquals("42", trigger.carrier.get("x-datadog-trace-id"));
    assertEquals("7", trigger.carrier.get("x-datadog-parent-id"));
  }

  @TableTest({
    "Scenario | Type   | Binary",
    "string   | String | false ",
    "binary   | Binary | true  "
  })
  void snsStringAndBinaryAttributesHaveTheSameCarrier(String type, boolean binary) {
    String attribute =
        "{\"Type\":"
            + toJson(type)
            + ",\"Value\":"
            + toJson(binary ? encode(CARRIER) : CARRIER)
            + "}";
    LambdaTrigger trigger =
        extract(
            "{\"Records\":[{\"Sns\":{\"TopicArn\":\"arn:aws:sns:us-east-1:123:topic\",\"MessageAttributes\":{\"_datadog\":"
                + attribute
                + "}}}]}");
    assertEquals("42", trigger.carrier.get("x-datadog-trace-id"));
    assertEquals("7", trigger.carrier.get("x-datadog-parent-id"));
  }

  @Test
  void nestedEnvelopesUseTheNearestCarrierAndLimitInferredSpanDepth() {
    String bridge =
        "{\"detail-type\":\"event\",\"source\":\"custom\",\"detail\":{\"_datadog\":{\"traceparent\":\"inner\"}}}";
    String sns =
        "{\"TopicArn\":\"arn:aws:sns:us-east-1:123:topic\",\"Message\":" + toJson(bridge) + "}";
    LambdaTrigger trigger = extract(sqs("{}", sns));
    assertEquals("inner", trigger.carrier.get("traceparent"));
    assertEquals("aws.sns", trigger.wrapped.name);
    assertNull(trigger.wrapped.wrapped);
    trigger =
        extract(
            sqs(
                "{\"dataType\":\"String\",\"stringValue\":\"{\\\"traceparent\\\":\\\"outer\\\"}\"}",
                sns));
    assertEquals("outer", trigger.carrier.get("traceparent"));
    assertEquals("inner", trigger.wrapped.carrier.get("traceparent"));
    assertEquals("sqs", trigger.tags.get("function_trigger.event_source"));
  }

  @TableTest({
    "Scenario         | Type   | Value | WrappedSns | Expected",
    "bad JSON         | String | '{'   | false      |         ",
    "bad base64       | Binary | '%'   | false      | inner   ",
    "bad UTF8         | Binary | /w==  | false      |         ",
    "decoded bad JSON | Binary | ew==  | false      |         ",
    "bad base64 SNS   | Binary | '%'   | true       | inner   ",
    "bad JSON SNS     | Binary | ew==  | true       |         "
  })
  void sqsAttributeDecodeFailureUsesWrappedCarrier(
      String type, String value, boolean wrappedSns, String expected) {
    String attribute =
        "{\"dataType\":"
            + toJson(type)
            + ",\""
            + ("Binary".equals(type) ? "binaryValue" : "stringValue")
            + "\":"
            + toJson(value)
            + "}";
    String body =
        "{\"detail-type\":\"event\",\"source\":\"custom\",\"detail\":{\"_datadog\":{\"traceparent\":\"inner\"}}}";
    if (wrappedSns) {
      body = "{\"TopicArn\":\"arn:aws:sns:us-east-1:123:topic\",\"Message\":" + toJson(body) + "}";
    }
    assertEquals(expected, extract(sqs(attribute, body)).carrier.get("traceparent"));
  }

  @Test
  void sqsKeepsAwsGeneratedContextSeparate() {
    String event = sqs("{}", "");
    Map<String, Object> payload = json(event);
    Map<String, Object> first = LambdaEventData.first(payload.get("Records"));
    first.put(
        "attributes",
        json(
            "{\"AWSTraceHeader\":\"Root=1-64cc2edd-112fbf1701d1355973a11d57;Parent=7d5a9776024b2d42;Sampled=0\"}"));
    LambdaTrigger trigger =
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap()).extract(payload);
    assertTrue(trigger.carrier.isEmpty());
    assertEquals("130944522478755159", trigger.generatedContext.get("x-datadog-trace-id"));
    assertNull(trigger.generatedContext.get("x-datadog-sampling-priority"));
  }

  @TableTest({
    "Scenario       | Headers                                                          | Expected",
    "array integers | '[{\"TraceParent\":[52,50]}]'                                    | 42      ",
    "array strings  | '[{\"TraceParent\":[\"52\",\"50\"]}]'                            | 42      ",
    "indexed object | '{\"0\":{\"TraceParent\":{\"1\":\"50\",\"0\":\"52\"}}}'          | 42      ",
    "skip bad index | '[{\"TraceParent\":{\"bad\":\"99\",\"1\":\"50\",\"0\":\"52\"}}]' | 42      ",
    "negative byte  | '[{\"TraceParent\":[-1]}]'                                       |         ",
    "large byte     | '[{\"TraceParent\":[256]}]'                                      |         ",
    "float byte     | '[{\"TraceParent\":[52.0]}]'                                     |         ",
    "invalid UTF8   | '[{\"TraceParent\":[255]}]'                                      |         ",
    "wrong type     | '[{\"TraceParent\":false}]'                                      |         "
  })
  void kafkaDecodesHeaderRepresentations(String headers, String expected) {
    LambdaTrigger trigger =
        extract(kafka("{\"topic-0\":[{\"topic\":\"topic\",\"headers\":" + headers + "}]}"));
    assertEquals(expected, trigger.carrier.get("traceparent"));
  }

  @Test
  void kafkaSelectsTheFirstTraceHeaderEvenWhenItsValueCannotBeDecoded() {
    String groups =
        "{\"z-0\":[{\"topic\":\"later\",\"headers\":[{\"traceparent\":[52,50]}]}],\"a-0\":[{\"topic\":\"first\",\"headers\":[{\"TraceParent\":[-1]}]}]}";
    LambdaTrigger trigger = extract(kafka(groups));
    assertEquals("first", trigger.resource);
    assertTrue(trigger.carrier.isEmpty());
  }

  @Test
  void kafkaPrefersARecordWithContextAndOtherwiseUsesTheFirstRecord() {
    String groups =
        "{\"topic-0\":[{\"topic\":\"first\"},{\"topic\":\"second\",\"headers\":[{\"traceparent\":[52,50]}]}]}";
    LambdaTrigger trigger = extract(kafka(groups));
    assertEquals("second", trigger.resource);
    assertEquals("42", trigger.carrier.get("traceparent"));
    assertEquals("first", extract(kafka(groups.replace("traceparent", "other"))).resource);
  }

  @Test
  void kinesisDecodesEmbeddedContextAndRecordMetadata() {
    LambdaTrigger trigger =
        extract(
            "{\"Records\":[{\"eventSourceARN\":\"arn:aws:kinesis:us-east-1:123:stream/test\",\"eventID\":\"shard:sequence\",\"kinesis\":{\"approximateArrivalTimestamp\":1.25,\"data\":"
                + toJson(encode("{\"_datadog\":" + CARRIER + "}"))
                + "}}]}");
    assertEquals("42", trigger.carrier.get("x-datadog-trace-id"));
    assertEquals("test", trigger.resource);
    assertEquals("shard", trigger.meta.get("shard_id"));
    assertEquals(1_250_000L, trigger.startMicros);
  }

  @Test
  void s3AndDynamoDbExposeMetadataWithoutACarrier() {
    LambdaTrigger s3 =
        extract(
            "{\"Records\":[{\"eventTime\":\"2026-01-01T00:00:00Z\",\"s3\":{\"bucket\":{\"name\":\"bucket\",\"arn\":\"arn:aws:s3:::bucket\"},\"object\":{\"key\":\"file\",\"size\":42}}}]}");
    assertEquals("aws.s3", s3.name);
    assertEquals("file", s3.meta.get("object_key"));
    assertEquals("42", s3.meta.get("object_size"));
    assertTrue(s3.carrier.isEmpty());
    LambdaTrigger dynamo =
        extract(
            "{\"Records\":[{\"eventName\":\"INSERT\",\"eventSourceARN\":\"arn:aws:dynamodb:us-east-1:123:table/test/stream/time\",\"dynamodb\":{\"ApproximateCreationDateTime\":1.5,\"SizeBytes\":42}}]}");
    assertEquals("INSERT test", dynamo.resource);
    assertEquals(1_500_000L, dynamo.startMicros);
    assertTrue(dynamo.carrier.isEmpty());
  }

  private static String sqs(String attribute, String body) {
    return "{\"Records\":[{\"eventSource\":\"aws:sqs\",\"eventSourceARN\":\"arn:aws:sqs:us-east-1:123:queue\",\"body\":"
        + (body.isEmpty() ? "\"\"" : toJson(body))
        + ",\"messageAttributes\":{\"_datadog\":"
        + attribute
        + "}}]}";
  }

  private static String kafka(String groups) {
    return "{\"eventSource\":\"aws:kafka\",\"eventSourceArn\":\"arn:aws:kafka:us-east-1:123:cluster/cluster/id\",\"records\":"
        + groups
        + "}";
  }

  private static String encode(String value) {
    return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }
}
