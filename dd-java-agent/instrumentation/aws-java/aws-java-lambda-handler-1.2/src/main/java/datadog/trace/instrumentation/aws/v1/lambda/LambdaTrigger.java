package datadog.trace.instrumentation.aws.v1.lambda;

import java.util.LinkedHashMap;
import java.util.Map;

/** Event-derived data, independent of the lifetime of the invocation and its inferred spans. */
final class LambdaTrigger {
  String name;
  String service;
  String resource;
  String type = "web";
  long startMicros;
  boolean async;
  final Map<String, String> meta = new LinkedHashMap<>();
  final Map<String, String> tags = new LinkedHashMap<>();
  Map<String, String> carrier = new LinkedHashMap<>();
  Map<String, String> generatedContext;
  LambdaTrigger wrapped;
  LambdaTriggerType httpType = LambdaTriggerType.UNKNOWN;

  enum LambdaTriggerType {
    API_GATEWAY_V1_REST,
    API_GATEWAY_V2_HTTP,
    API_GATEWAY_V2_WEBSOCKET,
    ALB,
    ALB_MULTI_VALUE,
    LAMBDA_URL,
    UNKNOWN
  }

  LambdaTrigger(String source, String arn, boolean async) {
    this.async = async;
    if (source != null) {
      tags.put("function_trigger.event_source", source);
      tags.put("function_trigger.event_source_arn", arn);
    }
  }

  LambdaTrigger span(String name, String service, String resource, long startMicros) {
    this.name = name;
    this.service = service;
    this.resource = resource;
    this.startMicros = startMicros;
    return this;
  }
}
