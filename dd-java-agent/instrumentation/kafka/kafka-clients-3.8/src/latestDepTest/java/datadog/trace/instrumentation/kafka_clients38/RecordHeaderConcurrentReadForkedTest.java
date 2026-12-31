package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.Executors.newFixedThreadPool;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.tabletest.junit.TableTest;

class RecordHeaderConcurrentReadForkedTest extends AbstractInstrumentationTest {
  @TableTest({
    "scenario                  | keyBufferType",
    "array-backed key matching | HEAP         ",
    "direct key decoding       | DIRECT       ",
    "read-only key decoding    | READ_ONLY    "
  })
  void preservesConcurrentReadsOfKeysAndValues(BufferType keyBufferType) throws Exception {
    UnderAgent.check(keyBufferType);
  }

  private enum BufferType {
    HEAP,
    DIRECT,
    READ_ONLY;
    ByteBuffer wrap(byte[] bytes) {
      switch (this) {
        case DIRECT:
          ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
          direct.put(bytes).flip();
          return direct;
        case READ_ONLY:
          return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
        default:
          return ByteBuffer.wrap(bytes);
      }
    }
  }

  private static final class UnderAgent {
    static void check(BufferType keyBufferType) throws Exception {
      RecordHeaderAccess access = RecordHeaderAccess.get();
      assertNotNull(access);
      RecordHeader[] headers = new RecordHeader[512];
      BufferType[] valueBufferTypes = BufferType.values();
      for (int i = 0; i < headers.length; i++) {
        headers[i] = new RecordHeader(
            keyBufferType.wrap("traceparent".getBytes(UTF_8)),
            valueBufferTypes[i % valueBufferTypes.length].wrap(new byte[] {'a'})
        );
      }

      int readers = 16;
      CyclicBarrier startRead = new CyclicBarrier(readers);
      ExecutorService executor = newFixedThreadPool(readers);
      try {
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < readers; i++) {
          boolean extract = i % 2 == 0;
          tasks.add(() -> {
            for (RecordHeader header : headers) {
              startRead.await(10, TimeUnit.SECONDS);
              assertEquals("traceparent", extract ? access.key(header) : header.key());
              // Race value materialization independently of key decoding.
              startRead.await(10, TimeUnit.SECONDS);
              assertEquals(
                  "a",
                  extract ? access.utf8Value(header) : new String(header.value(), UTF_8)
              );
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
