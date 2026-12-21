package datadog.communication.serialization;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChunkedStreamingBufferTest {

  private final List<Integer> chunkSizes = new ArrayList<>();
  private final ByteBuffer received = ByteBuffer.allocate(4096);
  private int messages;

  private final ChunkedBufferConsumer consumer =
      (messageCount, chunks) -> {
        this.messages = messageCount;
        for (ByteBuffer chunk : chunks) {
          this.chunkSizes.add(chunk.remaining());
          this.received.put(chunk.duplicate());
        }
      };

  /** The first chunk is the requested size, and each later chunk doubles. */
  @Test
  void aFirstChunkSizeSizesTheChunksThePayloadIsSplitInto() {
    ChunkedStreamingBuffer buffer = new ChunkedStreamingBuffer(4096, 64, this.consumer);
    byte[] payload = bytes(200);

    buffer.put(payload);
    assertTrue(buffer.mark());
    assertTrue(buffer.flush());

    assertEquals(asList(64, 128, 8), this.chunkSizes);
    assertEquals(1, this.messages);
    assertArrayEquals(payload, receivedBytes());
  }

  /** Without a first chunk size, chunks start at the default, so a small payload is one chunk. */
  @Test
  void theDefaultFirstChunkHoldsASmallPayload() {
    ChunkedStreamingBuffer buffer = new ChunkedStreamingBuffer(4096, this.consumer);

    buffer.put(bytes(200));
    buffer.mark();
    buffer.flush();

    assertEquals(singletonList(200), this.chunkSizes);
  }

  @Test
  void flushingWithoutACompletedMessageSendsNothing() {
    ChunkedStreamingBuffer buffer = new ChunkedStreamingBuffer(4096, 64, this.consumer);

    buffer.put(bytes(10)); // no mark: the message isn't complete
    assertFalse(buffer.flush());
    assertTrue(this.chunkSizes.isEmpty());
  }

  @Test
  void aWriteThatDoesNotFitThrows() {
    ChunkedStreamingBuffer buffer = new ChunkedStreamingBuffer(128, 64, this.consumer);

    assertThrows(BufferOverflowException.class, () -> buffer.put(bytes(129)));
  }

  private static byte[] bytes(int length) {
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) {
      bytes[i] = (byte) i;
    }
    return bytes;
  }

  private byte[] receivedBytes() {
    ByteBuffer view = (ByteBuffer) this.received.duplicate().flip();
    byte[] bytes = new byte[view.remaining()];
    view.get(bytes);
    return bytes;
  }
}
