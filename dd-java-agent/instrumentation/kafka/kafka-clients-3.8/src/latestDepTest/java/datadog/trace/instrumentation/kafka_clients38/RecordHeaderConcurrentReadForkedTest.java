package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.Test;

class RecordHeaderConcurrentReadForkedTest extends AbstractInstrumentationTest {
  @Test
  void preservesConcurrentReadsOfKeysWithoutAccessibleArrays() throws Exception {
    UnderAgent.check();
  }

  private static final class UnderAgent {
    static void check() throws Exception {
      KafkaMetadataTestHelper.update();
      RecordHeaderAccess access = RecordHeaderAccess.get();
      assertNotNull(access);
      RecordHeader[] headers = new RecordHeader[512];
      for (int i = 0; i < headers.length; i++) {
        byte[] key = "traceparent".getBytes(UTF_8);
        ByteBuffer buffer;
        if (i % 2 == 0) {
          buffer = ByteBuffer.allocateDirect(key.length);
          buffer.put(key).flip();
        } else {
          buffer = ByteBuffer.wrap(key).asReadOnlyBuffer();
        }
        headers[i] = new RecordHeader(buffer, ByteBuffer.wrap(new byte[] {'a'}));
      }

      int readers = 16;
      CyclicBarrier startRead = new CyclicBarrier(readers);
      ExecutorService executor = Executors.newFixedThreadPool(readers);
      try {
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < readers; i++) {
          boolean extract = i % 2 == 0;
          tasks.add(() -> {
            for (RecordHeader header : headers) {
              startRead.await(10, TimeUnit.SECONDS);
              assertEquals("traceparent", extract ? access.key(header) : header.key());
              assertEquals(
                  "a", extract ? access.utf8Value(header) : new String(header.value(), UTF_8));
            }
            return null;
          });
        }
        for (Future<Void> result : executor.invokeAll(tasks, 30, TimeUnit.SECONDS)) {
          result.get();
        }
      } finally {
        executor.shutdownNow();
        executor.awaitTermination(10, TimeUnit.SECONDS);
      }
    }
  }
}
