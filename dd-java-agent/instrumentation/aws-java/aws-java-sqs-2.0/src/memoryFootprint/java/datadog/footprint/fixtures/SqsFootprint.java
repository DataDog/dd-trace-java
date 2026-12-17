package datadog.footprint.fixtures;

import java.net.URI;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Function;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

public final class SqsFootprint {
  public static Function<Boolean, String> publisher(
      URI endpoint, Consumer<ExecutionAttributes> sample) {
    ExecutionInterceptor pendingContext =
        new ExecutionInterceptor() {
          @Override
          public void beforeTransmission(
              Context.BeforeTransmission context, ExecutionAttributes attributes) {
            if (context.request() instanceof SendMessageRequest
                && "held".equals(((SendMessageRequest) context.request()).messageBody())) {
              sample.accept(attributes);
            }
          }
        };
    SqsClient client =
        SqsClient.builder()
            .endpointOverride(endpoint)
            .region(Region.US_EAST_1)
            .credentialsProvider(
                StaticCredentialsProvider.create(AwsBasicCredentials.create("fixture", "fixture")))
            .httpClientBuilder(
                UrlConnectionHttpClient.builder()
                    .connectionTimeout(Duration.ofSeconds(30))
                    .socketTimeout(Duration.ofSeconds(120)))
            .overrideConfiguration(
                builder -> builder.retryPolicy(RetryPolicy.none()).addExecutionInterceptor(pendingContext))
            .build();
    return held ->
        client
            .sendMessage(
                request ->
                    request
                        .queueUrl(endpoint + "/000000000000/footprint")
                        .messageBody(held ? "held" : "normal"))
            .messageId();
  }
}
