package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.bootstrap.instrumentation.api.Tags.HTTP_STATUS;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND;
import static datadog.trace.bootstrap.instrumentation.api.Tags.SPAN_KIND_SERVER;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.json.JsonReader;
import datadog.trace.api.Config;
import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.DDTags;
import datadog.trace.api.TagMap;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ResourceNamePriorities;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import datadog.trace.config.inversion.ConfigHelper;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns the real invocation span in the native Lambda lifecycle. */
public final class LambdaInvocationHelper {
  /** Temporary development gate; remove together with the legacy Lambda path. */
  private static final boolean NATIVE_LAMBDA_TRACING_ENABLED = false;

  /** serde_json's default 128-slot budget rejects the container that consumes its last slot. */
  private static final int MAX_RESPONSE_DEPTH = 127;

  private final AgentTracer.TracerAPI tracer;
  private final AgentSpan invocation;
  private final Context context;
  private final String functionName;
  private final AtomicBoolean finished = new AtomicBoolean();

  private LambdaInvocationHelper(
      AgentTracer.TracerAPI tracer, AgentSpan invocation, Context context, String functionName) {
    this.tracer = tracer;
    this.invocation = invocation;
    this.context = context;
    this.functionName = functionName;
  }

  public static boolean isNativeLambdaTracingEnabled() {
    return NATIVE_LAMBDA_TRACING_ENABLED;
  }

  public static LambdaInvocationHelper start(
      AgentTracer.TracerAPI tracer,
      Config config,
      Object event,
      String requestId,
      String functionName,
      String functionVersion,
      String invokedArn) {
    functionName =
        valueOr(functionName, valueOr(ConfigHelper.env("AWS_LAMBDA_FUNCTION_NAME"), "lambda"));
    String serviceName =
        config.isServiceNameSetByUser()
            ? config.getServiceName()
            : config.isAwsServiceRepresentationEnabled()
                ? functionName.toLowerCase(Locale.ROOT)
                : "aws.lambda";
    AgentSpan span = null;
    Object appSecData = null;
    try {
      AgentSpanContext appSec = tracer.notifyLambdaRequestStart(event);
      TagContext data = appSec instanceof TagContext ? (TagContext) appSec : null;
      if (data != null) {
        appSecData = data.getRequestContextDataAppSec();
      }
      AgentTracer.SpanBuilder builder =
          tracer
              .buildSpan("aws-lambda", "aws.lambda")
              .ignoreActiveSpan()
              .asChildOf((AgentSpanContext) null)
              .withSpanType(DDSpanTypes.SERVERLESS)
              .withResourceName(functionName)
              .withServiceName(serviceName)
              .withTag("request_id", requestId)
              .withTag("functionname", functionName.toLowerCase(Locale.ROOT))
              .withTag("resource_names", functionName)
              .withTag("function_arn", invokedArn)
              .withTag("executedversion", functionVersion)
              .withTag(DDTags.ORIGIN_KEY, "lambda")
              .withTag(SPAN_KIND, SPAN_KIND_SERVER);
      if (data != null) {
        builder.withRequestContextData(RequestContextSlot.APPSEC, appSecData);
        if (data.getTags() != null) {
          for (TagMap.EntryReader tag : data.getTags()) {
            builder.withTag(tag.tag(), tag.stringValue());
          }
        }
      }
      span = builder.start();
      span.setServiceName(serviceName, "aws-lambda");
      return new LambdaInvocationHelper(tracer, span, Context.root().with(span), functionName);
    } catch (RuntimeException | Error failure) {
      try {
        tracer.notifyAppSecEnd(span, null);
      } catch (Throwable cleanupFailure) {
        if (cleanupFailure != failure) {
          failure.addSuppressed(cleanupFailure);
        }
      }
      try {
        if (span != null) {
          span.finish();
        } else if (appSecData instanceof Closeable) {
          ((Closeable) appSecData).close();
        }
      } catch (Throwable cleanupFailure) {
        if (cleanupFailure != failure) {
          failure.addSuppressed(cleanupFailure);
        }
      }
      throw failure;
    }
  }

  private static String valueOr(String value, String fallback) {
    return value == null || value.isEmpty() ? fallback : value;
  }

  @VisibleForTesting
  public AgentSpan span() {
    return invocation;
  }

  public ContextScope activate() {
    ContextScope contextScope = context.attach();
    try {
      ContextScope spanScope = tracer.activateSpan(invocation);
      return new ContextScope() {
        @Override
        public Context context() {
          return context;
        }

        @Override
        public void close() {
          try {
            spanScope.close();
          } finally {
            contextScope.close();
          }
        }
      };
    } catch (RuntimeException | Error failure) {
      contextScope.close();
      throw failure;
    }
  }

  public void onExit(Object result, Throwable error) {
    try {
      if (error != null) {
        invocation.addThrowable(error);
      }
    } finally {
      try {
        tracer.notifyAppSecEnd(invocation, error == null ? result : null);
      } finally {
        try {
          if (error == null) {
            recordResponseStatus(result);
          }
        } finally {
          invocation.setResourceName(functionName, ResourceNamePriorities.TAG_INTERCEPTOR);
        }
      }
    }
  }

  /** Records generic response status independently of the trigger and AppSec activation. */
  private void recordResponseStatus(Object result) {
    if (!(result instanceof ByteArrayOutputStream)) {
      return;
    }
    final int status;
    try {
      String response = ((ByteArrayOutputStream) result).toString(StandardCharsets.UTF_8.name());
      if (!StripInjectedContext.isJsonObject(response, MAX_RESPONSE_DEPTH)) {
        return;
      }
      // Strict validation above enforces our depth budget; the reader's safe mode caps it at 64.
      try (JsonReader reader = new JsonReader(new StringReader(response), false)) {
        Integer responseStatus = null;
        reader.beginObject();
        String name;
        while ((name = reader.nextName()) != null) {
          if ("statusCode".equals(name)) {
            // The last duplicate wins, including unsupported values that clear an earlier one.
            responseStatus = null;
            if (reader.startsWithDigit()) {
              Object value = reader.nextValue();
              responseStatus = value instanceof Integer ? (Integer) value : null;
            } else {
              reader.skipValue();
            }
          } else {
            reader.skipValue();
          }
        }
        reader.endObject();
        // Accept JSON integers; the existing core storage range is checked below.
        if (responseStatus == null) {
          return;
        }
        status = responseStatus;
      }
    } catch (IOException | RuntimeException ignored) {
      // A response we cannot inspect must not affect the application or invocation cleanup.
      return;
    }
    // Keep the existing core status range; zero is reserved for an unset status.
    if (status == 0 || status < Short.MIN_VALUE || status > Short.MAX_VALUE) {
      return;
    }
    invocation.setTag(HTTP_STATUS, Integer.toString(status));
    if (status >= 500 && status <= 599) {
      invocation.setError(true);
    }
  }

  public void finish() {
    if (!finished.compareAndSet(false, true)) {
      return;
    }
    try {
      invocation.finish();
    } finally {
      tracer.flush();
    }
  }
}
