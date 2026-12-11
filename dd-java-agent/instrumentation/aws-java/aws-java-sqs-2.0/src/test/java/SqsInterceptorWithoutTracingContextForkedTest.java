import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.datastreams.DataStreamsRemoteConfigTracer;
import datadog.trace.instrumentation.aws.v2.sqs.SqsInterceptor;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/**
 * Data Streams enabled at runtime with no tracing context on the request, as when general AWS SDK
 * tracing is off: sends must still go through.
 */
@WithConfig(key = "data.streams.enabled", value = "false")
class SqsInterceptorWithoutTracingContextForkedTest extends AbstractInstrumentationTest {
  private static final String QUEUE_URL = "http://localhost:4566/000000000000/queue";

  private static DataStreamsRemoteConfigTracer dataStreams;

  /** Installs a tracer with a recording DSM, since AbstractInstrumentationTest has none. */
  @BeforeAll
  static void installDataStreamsTracer() {
    dataStreams = DataStreamsRemoteConfigTracer.install(tracer, writer);
    tracer = dataStreams.tracer();
  }

  @AfterEach
  void disableDataStreams() throws Exception {
    dataStreams.toggleDataStreams(false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void sendsGoThroughWithoutATracingContext(boolean injectAttribute) throws Exception {
    injectSysConfig("sqs.inject.datadog.attribute.enabled", String.valueOf(injectAttribute));
    dataStreams.toggleDataStreams(true);
    SqsInterceptor interceptor = new SqsInterceptor();

    SendMessageRequest send =
        SendMessageRequest.builder().queueUrl(QUEUE_URL).messageBody("body").build();
    SdkRequest modifiedSend =
        assertDoesNotThrow(
            () -> interceptor.modifyRequest(modifyRequest(send), new ExecutionAttributes()));
    assertEquals("body", ((SendMessageRequest) modifiedSend).messageBody());
    // Nothing to propagate without a context
    assertFalse(((SendMessageRequest) modifiedSend).messageAttributes().containsKey("_datadog"));

    SendMessageBatchRequest batch =
        SendMessageBatchRequest.builder()
            .queueUrl(QUEUE_URL)
            .entries(SendMessageBatchRequestEntry.builder().id("1").messageBody("body").build())
            .build();
    SdkRequest modifiedBatch =
        assertDoesNotThrow(
            () -> interceptor.modifyRequest(modifyRequest(batch), new ExecutionAttributes()));
    assertEquals(1, ((SendMessageBatchRequest) modifiedBatch).entries().size());
    assertFalse(
        ((SendMessageBatchRequest) modifiedBatch)
            .entries()
            .get(0)
            .messageAttributes()
            .containsKey("_datadog"));
  }

  private static Context.ModifyRequest modifyRequest(SdkRequest request) {
    return () -> request;
  }
}
