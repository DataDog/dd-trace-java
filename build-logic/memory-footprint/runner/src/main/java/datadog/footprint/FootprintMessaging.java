package datadog.footprint;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

final class FootprintMessaging {
  private static final String TOPIC = "footprint";
  private static final String HELD = "held";
  private static final String NORMAL = "normal";

  @FunctionalInterface
  interface Operation {
    void run(boolean held) throws Exception;
  }

  record AwsRequest(ExecutionAttributes attributes, boolean sqs) {}

  static int startJoint(String broker, int capacity) throws IOException {
    var kafka = kafka(broker);
    var sqs = aws(true, capacity);
    // The local message driver is outside Spring MVC and carries no inbound request span.
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 2 * capacity);
    server.setExecutor(Executors.newFixedThreadPool(capacity));
    server.createContext("/kafka", exchange -> publish(exchange, kafka));
    server.createContext("/sqs", exchange -> publish(exchange, sqs));
    server.start();
    return server.getAddress().getPort();
  }

  private static void publish(HttpExchange exchange, Operation operation) throws IOException {
    try (exchange) {
      try {
        operation.run("value=1&hold=true".equals(exchange.getRequestURI().getQuery()));
        exchange.sendResponseHeaders(200, 1);
        exchange.getResponseBody().write('1');
      } catch (Exception failure) {
        failure.printStackTrace(System.err);
        exchange.sendResponseHeaders(500, -1);
      }
    }
  }

  static Operation kafka(String broker) {
    boolean module = FootprintFixtures.present();
    KafkaProducer<String, String> producer =
        module
            ? FootprintFixtures.create(
                "KafkaFootprint", "producer", new Class<?>[] {String.class}, broker)
            : new KafkaProducer<>(
                Map.of(
                    "bootstrap.servers", broker,
                    "acks", "all",
                    "enable.idempotence", "false",
                    "linger.ms", "90000",
                    "delivery.timeout.ms", "150000",
                    "max.block.ms", "30000"),
                new StringSerializer(),
                new StringSerializer());
    Function<Boolean, Future<RecordMetadata>> send =
        module
            ? FootprintFixtures.create(
                "KafkaFootprint", "publisher", new Class<?>[] {KafkaProducer.class}, producer)
            : held -> producer.send(new ProducerRecord<>(TOPIC, 0, "key", held ? HELD : NORMAL));
    return held -> {
      var pending = send.apply(held);
      if (held) FootprintProbe.hold(new Object[] {producer});
      producer.flush();
      pending.get(30, TimeUnit.SECONDS);
    };
  }

  /** Follow the 3.8 producer's queued user callbacks without adding Kafka's buffer pool. */
  static Collection<Object> kafkaCallbacks(Object producer) throws Exception {
    var callbacks = new ArrayList<Object>();
    Object accumulator = field(producer, "accumulator");
    Map<?, ?> topics = (Map<?, ?>) field(accumulator, "topicInfoMap");
    for (Object topic : topics.values()) {
      Map<?, ?> partitions = (Map<?, ?>) field(topic, "batches");
      for (Object queue : partitions.values()) {
        synchronized (queue) {
          for (Object batch : (Iterable<?>) queue) {
            for (Object thunk : (List<?>) field(batch, "thunks")) {
              Object appendCallback = field(thunk, "callback");
              if (appendCallback != null) {
                Object userCallback = field(appendCallback, "userCallback");
                if (userCallback != null && HeapGraph.agentType(userCallback.getClass())) {
                  callbacks.add(userCallback);
                }
              }
            }
          }
        }
      }
    }
    return callbacks;
  }

  private static Object field(Object owner, String name) throws ReflectiveOperationException {
    return HeapGraph.read(owner, owner.getClass().getDeclaredField(name));
  }

  static Operation aws(boolean sqs, int capacity) throws IOException {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 2 * capacity);
    server.setExecutor(Executors.newFixedThreadPool(capacity));
    server.createContext("/", exchange -> respond(exchange, sqs));
    server.start();
    URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    if (sqs && FootprintFixtures.present()) {
      Consumer<ExecutionAttributes> sample = attributes -> sampleAws(attributes, true);
      Function<Boolean, String> send =
          FootprintFixtures.create(
              "SqsFootprint",
              "publisher",
              new Class<?>[] {URI.class, Consumer.class},
              endpoint,
              sample);
      return held -> verifySqsResponse(send.apply(held));
    }
    var credentials =
        StaticCredentialsProvider.create(AwsBasicCredentials.create("fixture", "fixture"));
    var pendingContext =
        new ExecutionInterceptor() {
          @Override
          public void beforeTransmission(
              Context.BeforeTransmission context, ExecutionAttributes attributes) {
            if ((context.request() instanceof SendMessageRequest send
                    && HELD.equals(send.messageBody()))
                || (context.request() instanceof PutObjectRequest put && HELD.equals(put.key()))) {
              sampleAws(attributes, sqs);
            }
          }
        };
    if (sqs) {
      var client =
          SqsClient.builder()
              .endpointOverride(endpoint)
              .region(Region.US_EAST_1)
              .credentialsProvider(credentials)
              .httpClientBuilder(loopbackClient())
              .overrideConfiguration(heldRequest(pendingContext))
              .build();
      return held -> {
        var response =
            client.sendMessage(r ->
                r.queueUrl(endpoint + "/000000000000/footprint").messageBody(held ? HELD : NORMAL));
        verifySqsResponse(response.messageId());
      };
    }
    var client =
        S3Client.builder()
            .endpointOverride(endpoint)
            .region(Region.US_EAST_1)
            .forcePathStyle(true)
            .credentialsProvider(credentials)
            .httpClientBuilder(loopbackClient())
            .overrideConfiguration(heldRequest(pendingContext))
            .build();
    var upload = RequestBody.fromString("footprint");
    return held -> {
      var response = client.putObject(r -> r.bucket("footprint").key(held ? HELD : NORMAL), upload);
      if (response.eTag() == null) throw new IOException("Missing S3 ETag");
    };
  }

  private static void sampleAws(ExecutionAttributes attributes, boolean sqs) {
    FootprintProbe.sample(new AwsRequest(attributes, sqs));
  }

  private static UrlConnectionHttpClient.Builder loopbackClient() {
    return UrlConnectionHttpClient.builder()
        .connectionTimeout(Duration.ofSeconds(30))
        .socketTimeout(Duration.ofSeconds(120));
  }

  private static Consumer<ClientOverrideConfiguration.Builder> heldRequest(
      ExecutionInterceptor sampler) {
    // A retry can enter the capture gate twice after an intentionally delayed response.
    return builder -> builder.retryPolicy(RetryPolicy.none()).addExecutionInterceptor(sampler);
  }

  private static void verifySqsResponse(String messageId) throws IOException {
    if (!"footprint".equals(messageId)) throw new IOException("Unexpected SQS response");
  }

  static Collection<Object> awsContexts(ExecutionAttributes sample) {
    return sample.getAttributes().values().stream()
        .filter(value -> value != null && HeapGraph.agentType(value.getClass()))
        .toList();
  }

  private static void respond(HttpExchange exchange, boolean sqs) throws IOException {
    try (exchange) {
      try {
        if (sqs) {
          var request =
              new String(exchange.getRequestBody().readNBytes(8192), StandardCharsets.UTF_8);
          var body = JsonParser.parseString(request).getAsJsonObject();
          String message = body.get("MessageBody").getAsString();
          if (HELD.equals(message)) FootprintProbe.hold(new Object[0]);
          String digest =
              HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("MD5")
                          .digest(message.getBytes(StandardCharsets.UTF_8)));
          var result = new JsonObject();
          result.addProperty("MessageId", "footprint");
          result.addProperty("MD5OfMessageBody", digest);
          if (body.has("MessageAttributes")) {
            result.addProperty(
                "MD5OfMessageAttributes",
                stringAttributeDigest(body.getAsJsonObject("MessageAttributes")));
          }
          byte[] response = result.toString().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.0");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
        } else {
          exchange.getRequestBody().readNBytes(8192);
          if (exchange.getRequestURI().getPath().endsWith("/" + HELD))
            FootprintProbe.hold(new Object[0]);
          exchange.getResponseHeaders().set("ETag", "\"869d06a727133f76b36ee65ed260204e\"");
          exchange.getResponseHeaders().set("Content-Length", "0");
          exchange.sendResponseHeaders(200, -1);
        }
      } catch (Exception failure) {
        throw new IOException("Local AWS fixture failed", failure);
      }
    }
  }

  private static String stringAttributeDigest(JsonObject attributes) throws Exception {
    var digest = MessageDigest.getInstance("MD5");
    try (var bytes =
        new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      for (var entry : new TreeMap<>(attributes.asMap()).entrySet()) {
        JsonObject value = entry.getValue().getAsJsonObject();
        writeString(bytes, entry.getKey());
        writeString(bytes, value.get("DataType").getAsString());
        bytes.writeByte(1);
        writeString(bytes, value.get("StringValue").getAsString());
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void writeString(DataOutputStream output, String text) throws IOException {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    output.writeInt(bytes.length);
    output.write(bytes);
  }
}
