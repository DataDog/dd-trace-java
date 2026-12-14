package datadog.trace.instrumentation.aws.v2;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import org.tabletest.junit.TableTest;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

/**
 * Runs the real SDK credentials path (2.26+ accountId, read through the auth-scheme derived
 * AWS_CREDENTIALS attribute) end to end, which the 2.2.0 unit tests cannot reach.
 */
class DynamoDbCredentialsAccountTest extends AbstractInstrumentationTest {

  @TableTest({
    "Scenario              | Table Name                                           | Credentials Account | Expected Account",
    "Bare name, account    | orders                                               | 123456789012        | 123456789012    ",
    "Bare name, no account | orders                                               |                     |                 ",
    "Table ARN             | arn:aws:dynamodb:us-east-1:210987654321:table/orders | 123456789012        | 210987654321    "
  })
  void tagsTheTableOwner(String tableName, String credentialsAccount, String expectedAccount)
      throws Exception {
    AwsBasicCredentials credentials =
        AwsBasicCredentials.builder()
            .accessKeyId("key")
            .secretAccessKey("secret")
            .accountId(credentialsAccount)
            .build();
    try (DynamoDbClient client =
        DynamoDbClient.builder()
            .httpClient(new EmptyJsonHttpClient())
            .region(Region.US_EAST_1)
            .endpointOverride(URI.create("http://localhost"))
            .credentialsProvider(StaticCredentialsProvider.create(credentials))
            .build()) {
      client.getItem(
          GetItemRequest.builder().tableName(tableName).key(Collections.emptyMap()).build());
    }

    writer.waitForTraces(1);
    DDSpan span = writer.firstTrace().get(0);
    assertEquals(expectedAccount, span.getTag("aws_account"));
  }

  /** Answers every request with 200 and an empty JSON object, without any network I/O. */
  static final class EmptyJsonHttpClient implements SdkHttpClient {
    @Override
    public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
      return new ExecutableHttpRequest() {
        @Override
        public HttpExecuteResponse call() {
          return HttpExecuteResponse.builder()
              .response(SdkHttpResponse.builder().statusCode(200).build())
              .responseBody(
                  AbortableInputStream.create(
                      new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8))))
              .build();
        }

        @Override
        public void abort() {}
      };
    }

    @Override
    public void close() {}
  }
}
