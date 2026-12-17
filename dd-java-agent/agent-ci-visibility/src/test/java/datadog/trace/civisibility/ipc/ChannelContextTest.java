package datadog.trace.civisibility.ipc;

import static java.lang.Integer.BYTES;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedList;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

@DisabledIf(
    value = "datadog.environment.JavaVirtualMachine#isJ9",
    disabledReason = "JVM crash with OpenJ9")
class ChannelContextTest {

  private static final String LONG_MESSAGE =
      "this is a very long message that exceeds the size of the buffer";
  private static final String ANOTHER_LONG_MESSAGE =
      "this is another very long message that exceeds the size of the buffer";

  @Test
  void messageIsRead() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes("test"), channel);

    context.read(channel);

    // then
    assertEquals(1, messages.size());
    assertArrayEquals(bytes("test"), messages.poll());
  }

  @Test
  void messageEqualToBufferSizeIsRead() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes("123456"), channel);

    context.read(channel);

    // then
    assertEquals(1, messages.size());
    assertArrayEquals(bytes("123456"), messages.poll());
  }

  @Test
  void messageLargerThanBufferSizeIsRead() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes(LONG_MESSAGE), channel);

    context.read(channel);

    // then
    assertEquals(1, messages.size());
    assertArrayEquals(bytes(LONG_MESSAGE), messages.poll());
  }

  @Test
  void multipleMessagesAreRead() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes("t"), channel);
    writeMessage(bytes("e"), channel);
    writeMessage(bytes("s"), channel);
    writeMessage(bytes("t"), channel);

    context.read(channel);

    // then
    assertEquals(4, messages.size());
    assertArrayEquals(bytes("t"), messages.poll());
    assertArrayEquals(bytes("e"), messages.poll());
    assertArrayEquals(bytes("s"), messages.poll());
    assertArrayEquals(bytes("t"), messages.poll());
  }

  @Test
  void multipleMessagesLargerThanBufferSizeIsRead() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes(LONG_MESSAGE), channel);
    writeMessage(bytes(ANOTHER_LONG_MESSAGE), channel);

    context.read(channel);

    // then
    assertEquals(2, messages.size());
    assertArrayEquals(bytes(LONG_MESSAGE), messages.poll());
    assertArrayEquals(bytes(ANOTHER_LONG_MESSAGE), messages.poll());
  }

  @Test
  void multipleMessagesAreReadInTwoAttempts() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(bytes("t"), channel);
    writeMessage(bytes("e"), channel);

    context.read(channel);

    writeMessage(bytes("s"), channel);
    writeMessage(bytes("t"), channel);

    context.read(channel);

    // then
    assertEquals(4, messages.size());
    assertArrayEquals(bytes("t"), messages.poll());
    assertArrayEquals(bytes("e"), messages.poll());
    assertArrayEquals(bytes("s"), messages.poll());
    assertArrayEquals(bytes("t"), messages.poll());
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(ints = {1, 2, 4, 7, 8, 12, 13, 16, 21, 24, 100, 255, 256, 260, 300, 1000})
  void partialMessageLengthWrite(int length) throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    channel.writeInput((byte) (length >> 24)); // first byte of the message length

    context.read(channel);

    channel.writeInput((byte) (length >> 16)); // second byte of the message length
    channel.writeInput((byte) (length >> 8)); // third byte of the message length
    channel.writeInput((byte) length); // fourth byte of the message length

    byte[] message = new byte[length];
    Arrays.fill(message, (byte) 42);
    channel.writeInput(message);

    context.read(channel);

    // then
    assertEquals(1, messages.size());
    assertArrayEquals(message, messages.poll());
  }

  @Test
  void partialSecondMessageLengthWrite() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    // message length (4 bytes) + message (3 bytes) leave
    // 3 bytes in the buffer for the next message length,
    // which is not enough
    writeMessage(bytes("123"), channel);
    writeMessage(bytes("67890"), channel);

    context.read(channel);

    // then
    assertEquals(2, messages.size());
    assertArrayEquals(bytes("123"), messages.poll());
    assertArrayEquals(bytes("67890"), messages.poll());
  }

  @Test
  void messageWithLengthLargerThanMaxShortValue() throws IOException {
    // given
    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(10, messages);

    byte[] message = new byte[Short.MAX_VALUE + 1];
    ThreadLocalRandom.current().nextBytes(message);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    writeMessage(message, channel);

    context.read(channel);

    // then
    assertEquals(1, messages.size());
    assertArrayEquals(message, messages.poll());
  }

  @ParameterizedTest(name = "buffer capacity {0}")
  @ValueSource(ints = {4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16})
  void randomizedTest(int bufferCapacity) throws IOException {
    // given
    byte[][] generatedMessages = new byte[1000][];
    for (int i = 0; i < generatedMessages.length; i++) {
      generatedMessages[i] = new byte[ThreadLocalRandom.current().nextInt(1, 1000)];
      ThreadLocalRandom.current().nextBytes(generatedMessages[i]);
    }

    LinkedList<byte[]> messages = new LinkedList<>();
    ChannelContext context = collectingContext(bufferCapacity, messages);

    // when
    InMemoryReadableByteChannel channel = new InMemoryReadableByteChannel();
    for (int i = 0; i < generatedMessages.length; i++) {
      writeMessage(generatedMessages[i], channel);
      if (i % 10 == 0) {
        context.read(channel);
      }
    }
    context.read(channel);

    // then
    assertEquals(generatedMessages.length, messages.size());
    for (int i = 0; i < generatedMessages.length; i++) {
      assertArrayEquals(generatedMessages[i], messages.get(i));
    }
  }

  @TableTest({
    "scenario                                   | channelOutputBufferCapacity | responseLength",
    "output buffer smaller than length header   | 2                           | 4             ",
    "output buffer not aligned to length header | 3                           | 4             ",
    "output buffer one byte short of response   | 7                           | 8             ",
    "response smaller than output buffer        | 8                           | 4             ",
    "response one byte short of output buffer   | 8                           | 7             ",
    "response equal to output buffer            | 8                           | 8             ",
    "response twice the output buffer           | 8                           | 16            ",
    "large response equal to output buffer      | 256                         | 256           ",
    "response four times the output buffer      | 256                         | 1024          ",
    "1 MiB response                             | 256                         | 1048576       "
  })
  void responseIsWritten(int channelOutputBufferCapacity, int responseLength) throws IOException {
    // given
    byte[] expectedResponse = new byte[responseLength];
    ThreadLocalRandom.current().nextBytes(expectedResponse);

    ChannelContext context =
        new ChannelContext(
            10,
            buffer -> {
              ByteBuffer header = ByteBuffer.allocate(BYTES);
              header.putInt(expectedResponse.length);
              header.flip();
              return new ByteBuffer[] {header, ByteBuffer.wrap(expectedResponse)};
            });

    // when
    InMemoryReadableByteChannel channel =
        new InMemoryReadableByteChannel(channelOutputBufferCapacity);
    writeMessage(bytes("test"), channel);

    context.read(channel);
    while (context.hasPendingResponses()) {
      context.write(channel);
    }

    byte[] response = readMessage(channel);

    // then
    assertArrayEquals(expectedResponse, response);
  }

  private static ChannelContext collectingContext(int bufferCapacity, Deque<byte[]> messages) {
    return new ChannelContext(
        bufferCapacity,
        buffer -> {
          messages.offer(buffer.array());
          return new ByteBuffer[0];
        });
  }

  private static byte[] bytes(String message) {
    return message.getBytes(UTF_8);
  }

  private static void writeMessage(byte[] bytes, InMemoryReadableByteChannel channel) {
    ByteBuffer header = ByteBuffer.allocate(BYTES);
    header.putInt(bytes.length);
    header.flip();
    channel.writeInput(header.array());
    channel.writeInput(bytes);
  }

  private static byte[] readMessage(InMemoryReadableByteChannel channel) {
    byte[] output = channel.readOutput();
    return Arrays.copyOfRange(output, BYTES, output.length);
  }

  private static final class InMemoryReadableByteChannel implements ByteChannel {
    private boolean closed;
    private boolean eos;
    private final Deque<byte[]> input = new ArrayDeque<>();
    private final Deque<byte[]> output = new ArrayDeque<>();

    private final int outputBufferCapacity;

    InMemoryReadableByteChannel() {
      this(Integer.MAX_VALUE);
    }

    InMemoryReadableByteChannel(int outputBufferCapacity) {
      this.outputBufferCapacity = outputBufferCapacity;
    }

    void writeInput(byte... bytes) {
      input.offer(bytes);
    }

    byte[] readOutput() {
      int cumulativeSize = 0;
      for (byte[] chunk : output) {
        cumulativeSize += chunk.length;
      }

      int index = 0;
      byte[] bytes = new byte[cumulativeSize];
      while (!output.isEmpty()) {
        byte[] chunk = output.poll();
        System.arraycopy(chunk, 0, bytes, index, chunk.length);
        index += chunk.length;
      }
      return bytes;
    }

    void eos() {
      eos = true;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
      if (closed) {
        throw new IOException("Channel is closed");
      }
      if (eos && input.isEmpty()) {
        return -1;
      }

      int read = 0;
      while (!input.isEmpty() && dst.remaining() > 0) {
        byte[] chunk = input.poll();
        if (dst.remaining() >= chunk.length) {
          dst.put(chunk);
          read += chunk.length;
        } else {
          byte[] whatFits = new byte[dst.remaining()];
          byte[] remainder = new byte[chunk.length - dst.remaining()];
          System.arraycopy(chunk, 0, whatFits, 0, whatFits.length);
          System.arraycopy(chunk, whatFits.length, remainder, 0, remainder.length);

          dst.put(whatFits);
          input.offerFirst(remainder);
          read += whatFits.length;
        }
      }
      return read;
    }

    @Override
    public boolean isOpen() {
      return !closed;
    }

    @Override
    public void close() {
      closed = true;
    }

    @Override
    public int write(ByteBuffer src) {
      int length = Math.min(outputBufferCapacity, src.remaining());
      byte[] bytes = new byte[length];
      src.get(bytes, 0, length);
      output.offer(bytes);
      return length;
    }
  }
}
