package datadog.trace.instrumentation.mongo;

import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.ConnectionString;
import com.mongodb.async.SingleResultCallback;
import com.mongodb.async.client.MongoClient;
import com.mongodb.async.client.MongoClientSettings;
import com.mongodb.async.client.MongoClients;
import com.mongodb.async.client.MongoDatabase;
import com.mongodb.connection.ClusterSettings;
import com.mongodb.event.CommandFailedEvent;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.event.CommandSucceededEvent;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.propagation.W3CTraceParent;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.BsonDocument;
import org.bson.BsonDocumentWrapper;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.BsonWriter;
import org.bson.Document;
import org.bson.codecs.DocumentCodec;
import org.bson.codecs.EncoderContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

abstract class AsyncMongoDbmTest extends AbstractInstrumentationTest {
  private static MongoDBContainer mongo;

  @BeforeAll
  static void startMongo() {
    mongo =
        new MongoDBContainer(
            DockerImageName.parse(System.getProperty("test.mongo.image"))
                .asCompatibleSubstituteFor("mongo"));
    mongo.start();
  }

  @AfterAll
  static void stopMongo() {
    if (mongo != null) {
      mongo.stop();
    }
  }

  @TableTest({
    "scenario          | warmConnection",
    "cold connection   | false         ",
    "warmed connection | true          "
  })
  void asyncCommandRetainsCorrelationAndListenerParenting(boolean warmConnection) throws Exception {
    String marker = UUID.randomUUID().toString();
    AtomicReference<String> commandComment = new AtomicReference<>();
    AtomicReference<AgentSpan> listenerWork = new AtomicReference<>();
    AtomicReference<AgentSpan> listenerCaller = new AtomicReference<>();
    AtomicReference<Throwable> listenerFailure = new AtomicReference<>();
    CommandListener observer =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            if (!"ping".equals(event.getCommandName())) {
              return;
            }
            if (!event.getCommand().containsKey("comment")) {
              return;
            }
            String comment = event.getCommand().getString("comment").getValue();
            if (!comment.startsWith(marker)) {
              return;
            }
            commandComment.set(comment);
            try {
              AgentSpan caller = AgentSpan.current();
              listenerCaller.set(caller);
              AgentSpan work = tracer.startSpan("test", "command-listener");
              listenerWork.set(work);
              try (ContextScope ignored = tracer.attach(tracer.currentContext().with(work))) {
                assertSame(work, AgentSpan.current());
              } finally {
                work.finish();
              }
            } catch (Throwable error) {
              // The driver catches listener exceptions; bring assertion failures back to the test.
              listenerFailure.set(error);
            }
          }

          @Override
          public void commandSucceeded(CommandSucceededEvent event) {}

          @Override
          public void commandFailed(CommandFailedEvent event) {}
        };
    MongoClientSettings settings =
        MongoClientSettings.builder()
            .clusterSettings(
                ClusterSettings.builder()
                    .applyConnectionString(new ConnectionString(mongo.getReplicaSetUrl()))
                    .build())
            .addCommandListener(observer)
            .build();
    try (MongoClient client = MongoClients.create(settings)) {
      MongoDatabase database = client.getDatabase("database");
      if (warmConnection) {
        CompletableFuture<Document> warmed = new CompletableFuture<>();
        database.runCommand(new BsonDocument("ping", new BsonInt32(1)), callback(warmed));
        warmed.get(20, TimeUnit.SECONDS);
        tracer.flush();
        writer.start();
      }
      AgentSpan parent = tracer.startSpan("test", "caller");
      parent.setTag("peer.service", "unrelated-backend");
      try (ContextScope ignored = tracer.attach(tracer.currentContext().with(parent))) {
        CompletableFuture<Document> completed = new CompletableFuture<>();
        database.runCommand(
            new BsonDocument("ping", new BsonInt32(1)).append("comment", new BsonString(marker)),
            callback(completed));
        assertNotNull(completed.get(20, TimeUnit.SECONDS));
        assertSame(parent, AgentSpan.current());
      } finally {
        parent.finish();
      }
      assertNull(listenerFailure.get());
      blockUntilTracesMatch(traces -> traces.stream().mapToInt(List::size).sum() >= 3);
      List<DDSpan> spans = writer.stream().flatMap(List::stream).collect(toList());
      List<DDSpan> commands =
          spans.stream()
              .filter(span -> "java-mongo".equals(span.getTag("component")))
              .collect(toList());
      assertEquals(
          1, commands.size(), "The pending span must be claimed, not finished and replaced");
      DDSpan command = commands.get(0);
      assertTrue(command.isFinished());
      assertFalse(command.isError());
      assertNotNull(commandComment.get());
      assertFalse(commandComment.get().contains("ddprs='unrelated-backend'"));
      assertTrue(
          commandComment.get().contains("traceparent='" + W3CTraceParent.from(command) + "'"));
      DDSpan work = (DDSpan) listenerWork.get();
      assertNotNull(work);
      assertNotEquals(command.getSpanId(), work.getParentId());
      AgentSpan caller = listenerCaller.get();
      assertEquals(caller == null ? 0 : caller.getSpanId(), work.getParentId());
      assertEquals(caller == null ? 0 : caller.getSpanId(), command.getParentId());
      if (warmConnection) {
        assertEquals(parent.getSpanId(), command.getParentId());
      }
    }
  }

  @Test
  void failedCommentSerializationPreservesDriverFailure() throws Exception {
    try (MongoClient client = MongoClients.create(mongo.getReplicaSetUrl())) {
      MongoDatabase database = client.getDatabase("database");
      CompletableFuture<Document> warmed = new CompletableFuture<>();
      database.runCommand(new BsonDocument("ping", new BsonInt32(1)), callback(warmed));
      warmed.get(20, TimeUnit.SECONDS);
      tracer.flush();
      writer.start();

      AgentSpan parent = tracer.startSpan("test", "caller");
      try (ContextScope ignored = tracer.attach(tracer.currentContext().with(parent))) {
        CompletableFuture<Document> completed = new CompletableFuture<>();
        database.runCommand(
            new Document("ping", 1).append("invalid\u0000key", 1), callback(completed));
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> completed.get(20, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("null character"));
        assertSame(parent, AgentSpan.current());
      } finally {
        parent.finish();
      }
      writer.waitForTraces(1);
      List<DDSpan> commands =
          writer.stream()
              .flatMap(List::stream)
              .filter(span -> MongoDecorator.OPERATION_NAME.equals(span.getOperationName()))
              .collect(toList());
      assertEquals(1, commands.size());
      DDSpan command = commands.get(0);
      assertTrue(command.isFinished());
      assertEquals(parent.getSpanId(), command.getParentId());
    }
  }

  @Test
  void commandEncodingRetainsCallerParenting() throws Exception {
    AtomicReference<AgentSpan> encodingCaller = new AtomicReference<>();
    AtomicReference<AgentSpan> encodingWork = new AtomicReference<>();
    DocumentCodec codec =
        new DocumentCodec() {
          @Override
          public void encode(BsonWriter bsonWriter, Document document, EncoderContext context) {
            encodingCaller.set(AgentSpan.current());
            AgentSpan work = tracer.startSpan("test", "command-encoding");
            encodingWork.set(work);
            try (ContextScope ignored = tracer.attach(tracer.currentContext().with(work))) {
              super.encode(bsonWriter, document, context);
            } finally {
              work.finish();
            }
          }
        };
    try (MongoClient client = MongoClients.create(mongo.getReplicaSetUrl())) {
      MongoDatabase database = client.getDatabase("database");
      CompletableFuture<Document> warmed = new CompletableFuture<>();
      database.runCommand(new BsonDocument("ping", new BsonInt32(1)), callback(warmed));
      warmed.get(20, TimeUnit.SECONDS);
      tracer.flush();
      writer.start();

      AgentSpan parent = tracer.startSpan("test", "caller");
      try (ContextScope ignored = tracer.attach(tracer.currentContext().with(parent))) {
        CompletableFuture<Document> completed = new CompletableFuture<>();
        database.runCommand(
            new BsonDocumentWrapper<>(new Document("ping", 1), codec), callback(completed));
        assertNotNull(completed.get(20, TimeUnit.SECONDS));
        assertSame(parent, AgentSpan.current());
      } finally {
        parent.finish();
      }
      writer.waitForTraces(1);
      assertSame(parent, encodingCaller.get());
      assertNotNull(encodingWork.get());
      assertEquals(parent.getSpanId(), ((DDSpan) encodingWork.get()).getParentId());
      assertEquals(3, writer.get(0).size());
    }
  }

  private static <T> SingleResultCallback<T> callback(CompletableFuture<T> result) {
    return (value, error) -> {
      if (error != null) {
        result.completeExceptionally(error);
      } else {
        result.complete(value);
      }
    };
  }
}
