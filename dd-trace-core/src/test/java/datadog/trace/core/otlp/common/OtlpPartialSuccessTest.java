package datadog.trace.core.otlp.common;

import static datadog.trace.core.otlp.common.OtlpPartialSuccess.MAX_BODY_BYTES;
import static datadog.trace.core.otlp.common.OtlpPartialSuccess.MAX_MESSAGE_CHARS;
import static datadog.trace.core.otlp.common.OtlpPartialSuccess.loggable;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.common.writer.RemoteApi;
import datadog.trace.core.otlp.common.OtlpPartialSuccess.Format;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import javax.annotation.Nullable;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class OtlpPartialSuccessTest {
  private static final Request REQUEST =
      new Request.Builder().url("http://localhost:4318/v1/traces").build();

  @Test
  void protobufPartialSuccessIsRead() {
    assertPartial(7, "bad points", read(protoResponse(7, "bad points"), Format.PROTOBUF));
    assertPartial(3, null, read(protoResponse(3, null), Format.PROTOBUF));
    assertPartial(2, null, read(protoResponse(2, ""), Format.PROTOBUF));
    assertPartial(1, "two  lines", read(protoResponse(1, "two\r\nlines"), Format.PROTOBUF));
  }

  @Test
  void loggedUrlHasNoCredentials() {
    Request request =
        new Request.Builder().url("https://user:secret@collector:4318/v1/traces?token=t#f").build();
    Response response = response(new byte[0]).newBuilder().request(request).build();

    assertEquals(
        "https://collector:4318/v1/traces", OtlpPartialSuccess.loggableUrl(response).toString());
  }

  @Test
  void errorMessageIsMadeSafeToLog() {
    assertNull(loggable(null));
    assertNull(loggable(""));
    assertEquals("a b c", loggable("a\0b\tc"));
    // a line separator, a paragraph separator, then two format characters: a bidi override and a
    // zero-width space
    assertEquals("a b c d e", loggable("a\u2028b\u2029c\u202Ed\u200Be"));
    assertEquals(xs(MAX_MESSAGE_CHARS), loggable(xs(MAX_MESSAGE_CHARS)));
    // a cut message keeps room for the suffix, so it's never longer than the limit
    String cut = xs(MAX_MESSAGE_CHARS - 3) + "...";
    assertEquals(cut, loggable(xs(MAX_MESSAGE_CHARS + 1)));
    assertEquals(MAX_MESSAGE_CHARS, cut.length());
    // a surrogate pair across the cut is dropped whole
    assertEquals(
        xs(MAX_MESSAGE_CHARS - 4) + "...",
        loggable(xs(MAX_MESSAGE_CHARS - 4) + "\uD83D\uDE00" + xs(4)));
  }

  @Test
  void protobufUnknownFieldsAreSkipped() {
    byte[] partialSuccess =
        new Buffer()
            .write(varintField(9, 123)) // unknown varint
            .write(new byte[] {(byte) (10 << 3 | 1), 1, 2, 3, 4, 5, 6, 7, 8}) // fixed64
            .write(new byte[] {(byte) (11 << 3 | 5), 1, 2, 3, 4}) // fixed32
            .write(lengthDelimited(12, "x".getBytes(UTF_8))) // unknown bytes
            .write(varintField(1, 4))
            .write(lengthDelimited(2, "why".getBytes(UTF_8)))
            .readByteArray();
    byte[] response =
        new Buffer()
            .write(lengthDelimited(2, "ignored".getBytes(UTF_8))) // unknown response field
            .write(varintField(1, 99)) // field 1 with the wrong wire type is unknown
            .write(lengthDelimited(1, partialSuccess))
            .write(new byte[] {(byte) (3 << 3 | 5), 0, 0, 0, 0})
            .readByteArray();

    assertPartial(4, "why", read(response, Format.PROTOBUF));
  }

  @TableTest({
    "scenario                 | format   | body                                  ",
    "empty body               | PROTOBUF | ''                                    ",
    "empty partial success    | PROTOBUF | 0A 00                                 ",
    "explicit defaults        | PROTOBUF | 0A 02 12 00                           ",
    "warning only             | PROTOBUF | 0A 03 12 01 77                        ",
    "negative count           | PROTOBUF | 0A 0B 08 FF FF FF FF FF FF FF FF FF 01",
    "truncated varint         | PROTOBUF | 0A 02 08 FF                           ",
    "overlong varint          | PROTOBUF | 08 FF FF FF FF FF FF FF FF FF FF 01   ",
    "field 0                  | PROTOBUF | 00 01                                 ",
    "group wire type          | PROTOBUF | 0B                                    ",
    "truncated length         | PROTOBUF | 0A 05 08 01                           ",
    "truncated fixed64        | PROTOBUF | 09 01 02                              ",
    "truncated fixed32        | PROTOBUF | 0D 01                                 ",
    "truncated nested message | PROTOBUF | 0A 04 12 09 61 62                     ",
    "empty gRPC message       | GRPC     | 00 00 00 00 00                        ",
    "truncated gRPC header    | GRPC     | 00 00 00                              ",
    "truncated gRPC body      | GRPC     | 00 00 00 00 05 0A                     ",
    "huge gRPC length         | GRPC     | 00 FF 00 00 00 0A                     ",
    "invalid gRPC flag        | GRPC     | 02 00 00 00 00                        "
  })
  void protobufWithoutRejectedItemsIsFullSuccess(Format format, String body) {
    assertNull(read(hex(body), format));
  }

  @TableTest({
    "signal      | field              | count   ",
    "spans       | rejectedSpans      | '\"12\"'",
    "data points | rejectedDataPoints | 12      ",
    "log records | rejectedLogRecords | '\"12\"'"
  })
  void jsonPartialSuccessIsRead(String field, String count) {
    String json =
        "{\"partialSuccess\":{\"" + field + "\":" + count + ",\"errorMessage\":\"too old\"}}";

    assertPartial(12, "too old", read(json.getBytes(UTF_8), Format.JSON));
  }

  @Test
  void jsonUnknownFieldsAreSkipped() {
    String json =
        "{\"extra\":[1,{\"a\":true}],\"partialSuccess\":"
            + "{\"other\":{\"x\":1},\"rejectedDataPoints\":2,\"errorMessage\":\"m\"},\"z\":null}";

    assertPartial(2, "m", read(json.getBytes(UTF_8), Format.JSON));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "{}",
        "{\"partialSuccess\":{}}",
        "{\"partialSuccess\":null}",
        "{\"partialSuccess\":{\"rejectedSpans\":null,\"errorMessage\":null}}",
        "{\"partialSuccess\":{\"rejectedSpans\":\"0\",\"errorMessage\":\"\"}}",
        "{\"partialSuccess\":{\"errorMessage\":\"slow down\"}}",
        "{\"partialSuccess\":{\"rejectedSpans\":\"-3\"}}",
        "{\"partialSuccess\":\"nope\"}",
        "{\"partial_success\":{\"rejected_spans\":\"1\"}}",
        "{\"partialSuccess\":{\"rejected_spans\":\"1\"}}",
        "not json",
        "[1,2]",
        "{\"partialSuccess\":{\"rejectedSpans\":\"many\"}}",
        "{\"partialSuccess\":{\"rejectedSpans\":1.5}}",
        "{\"partialSuccess\":{\"rejectedSpans\":99999999999999999999}}",
        "{\"partialSuccess\":{\"rejectedSpans\":3"
      })
  void jsonWithoutRejectedItemsIsFullSuccess(String json) {
    assertNull(read(json.getBytes(UTF_8), Format.JSON));
  }

  @Test
  void grpcMessageIsUnframed() {
    assertPartial(6, "dropped", read(grpcFrame(0, protoResponse(6, "dropped")), Format.GRPC));
  }

  @Test
  void gzipGrpcMessageIsDecompressed() throws IOException {
    Response response =
        response(grpcFrame(1, gzip(protoResponse(6, "dropped"))), "grpc-encoding", "gzip");

    assertPartial(6, "dropped", OtlpPartialSuccess.read(response, Format.GRPC));
  }

  @Test
  void otherwiseCompressedGrpcMessageIsFullSuccess() throws IOException {
    byte[] compressed = grpcFrame(1, gzip(protoResponse(6, null)));

    assertNull(read(compressed, Format.GRPC)); // compressed flag without grpc-encoding
    Response snappy = response(compressed, "grpc-encoding", "snappy");
    assertNull(OtlpPartialSuccess.read(snappy, Format.GRPC));
  }

  @Test
  void oversizedGzipGrpcMessageIsTooLarge() throws IOException {
    byte[] large = new byte[MAX_BODY_BYTES + 1];
    Response response = response(grpcFrame(1, gzip(large)), "grpc-encoding", "gzip");

    assertThrows(
        OtlpResponseTooLargeException.class, () -> OtlpPartialSuccess.read(response, Format.GRPC));
  }

  @TableTest({
    "scenario | format  ",
    "protobuf | PROTOBUF",
    "gRPC     | GRPC    "
  })
  void messageAtTheCapIsRead(Format format) {
    byte[] message = padded(protoResponse(1, null), MAX_BODY_BYTES);
    byte[] body = format == Format.GRPC ? grpcFrame(0, message) : message; // gRPC: cap + 5 bytes

    assertPartial(1, null, read(body, format));
  }

  @TableTest({
    "scenario | format  ",
    "protobuf | PROTOBUF",
    "gRPC     | GRPC    "
  })
  void tooLargeResponseIsANonRetryableFailure(Format format) {
    byte[] message = padded(protoResponse(1, null), MAX_BODY_BYTES + 1);
    byte[] body = format == Format.GRPC ? grpcFrame(0, message) : message;

    RemoteApi.Response result = OtlpPartialSuccess.successResponse(response(body), format);

    assertFalse(result.success());
    Throwable error = result.exception().orElse(null);
    if (format == Format.GRPC) {
      OtlpGrpcStatusException grpcError = assertInstanceOf(OtlpGrpcStatusException.class, error);
      assertEquals("RESOURCE_EXHAUSTED", grpcError.statusName());
      assertTrue(grpcError.getMessage().startsWith("gRPC status 8: "));
    } else {
      assertInstanceOf(OtlpResponseTooLargeException.class, error);
      assertEquals(200, result.status().getAsInt()); // the receiver's status is kept
    }
  }

  @Test
  void compressedBodyIsFullSuccess() throws IOException {
    Response gzip = response(gzip(protoResponse(1, null)), "Content-Encoding", "gzip");
    assertNull(OtlpPartialSuccess.read(gzip, Format.PROTOBUF));

    Response identity = response(protoResponse(1, null), "Content-Encoding", "identity");
    assertNotNull(OtlpPartialSuccess.read(identity, Format.PROTOBUF));
  }

  @Test
  void missingBodyIsFullSuccess() throws IOException {
    Response response =
        new Response.Builder()
            .request(REQUEST)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .build();

    assertNull(OtlpPartialSuccess.read(response, Format.PROTOBUF));
  }

  @Test
  void emptyBodyIsNotRead() throws IOException {
    Response response =
        response(new byte[0])
            .newBuilder()
            .body(ResponseBody.create(null, 0, Okio.buffer(unreadableSource())))
            .build();

    assertNull(OtlpPartialSuccess.read(response, Format.PROTOBUF));
  }

  @Test
  void declaredOversizedBodyIsTooLargeWithoutReading() {
    Response response =
        response(new byte[0])
            .newBuilder()
            .body(ResponseBody.create(null, MAX_BODY_BYTES + 1L, Okio.buffer(unreadableSource())))
            .build();

    assertThrows(
        OtlpResponseTooLargeException.class,
        () -> OtlpPartialSuccess.read(response, Format.PROTOBUF));
  }

  @Test
  void readHasAnOverallDeadlineThatIsRestored() throws IOException {
    Timeout timeout = new Timeout().timeout(1, TimeUnit.SECONDS);
    long laterDeadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    timeout.deadlineNanoTime(laterDeadline);
    long[] deadlineDuringRead = new long[1];
    byte[] message = protoResponse(2, null);
    Source source =
        new ForwardingSource(new Buffer().write(message)) {
          @Override
          public long read(Buffer sink, long byteCount) throws IOException {
            deadlineDuringRead[0] = timeout.deadlineNanoTime();
            return super.read(sink, byteCount);
          }

          @Override
          public Timeout timeout() {
            return timeout;
          }
        };
    Response response =
        response(new byte[0])
            .newBuilder()
            .body(ResponseBody.create(null, -1, Okio.buffer(source)))
            .build();

    assertPartial(2, null, OtlpPartialSuccess.read(response, Format.PROTOBUF));
    // the read timeout, not the later deadline, bounded the read
    assertTrue(deadlineDuringRead[0] - System.nanoTime() <= TimeUnit.SECONDS.toNanos(1));
    assertEquals(laterDeadline, timeout.deadlineNanoTime());
  }

  @Test
  void unreadableBodyIsFullSuccess() throws IOException {
    Source failing =
        new Source() {
          @Override
          public long read(Buffer sink, long byteCount) throws IOException {
            throw new IOException("stream reset");
          }

          @Override
          public Timeout timeout() {
            return Timeout.NONE;
          }

          @Override
          public void close() {}
        };
    Response response =
        response(new byte[0])
            .newBuilder()
            .body(ResponseBody.create(null, -1, Okio.buffer(failing)))
            .build();

    assertNull(OtlpPartialSuccess.read(response, Format.PROTOBUF));
  }

  /** A source that fails the test when read. */
  private static Source unreadableSource() {
    return new Source() {
      @Override
      public long read(Buffer sink, long byteCount) {
        throw new AssertionError("the body was read");
      }

      @Override
      public Timeout timeout() {
        return Timeout.NONE;
      }

      @Override
      public void close() {}
    };
  }

  /** An {@code Export*ServiceResponse} with the given {@code partial_success}. */
  static byte[] protoResponse(long rejected, @Nullable String errorMessage) {
    Buffer partialSuccess = new Buffer();
    if (rejected != 0) {
      partialSuccess.write(varintField(1, rejected));
    }
    if (errorMessage != null) {
      partialSuccess.write(lengthDelimited(2, errorMessage.getBytes(UTF_8)));
    }
    return lengthDelimited(1, partialSuccess.readByteArray());
  }

  /** A gRPC length-prefixed message. */
  static byte[] grpcFrame(int compressedFlag, byte[] message) {
    return new Buffer()
        .writeByte(compressedFlag)
        .writeInt(message.length)
        .write(message)
        .readByteArray();
  }

  static byte[] gzip(byte[] bytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(bytes);
    }
    return out.toByteArray();
  }

  private static String xs(int count) {
    char[] chars = new char[count];
    Arrays.fill(chars, 'x');
    return new String(chars);
  }

  private static void assertPartial(
      long rejected, @Nullable String errorMessage, @Nullable OtlpPartialSuccess partial) {
    assertNotNull(partial);
    assertEquals(rejected, partial.rejected);
    assertEquals(errorMessage, partial.errorMessage);
  }

  /** Pads a protobuf message to {@code size} bytes with an unknown bytes field. */
  private static byte[] padded(byte[] message, int size) {
    int padding = size - message.length - 1; // the tag
    while (padding + varint(padding).length > size - message.length - 1) {
      padding--; // the length prefix takes some of the room
    }
    byte[] bytes =
        new Buffer()
            .write(message)
            .writeByte(15 << 3 | 2)
            .write(varint(padding))
            .write(new byte[padding])
            .readByteArray();
    assertEquals(size, bytes.length);
    return bytes;
  }

  private static byte[] varintField(int field, long value) {
    return new Buffer().write(varint(field << 3)).write(varint(value)).readByteArray();
  }

  private static byte[] lengthDelimited(int field, byte[] value) {
    return new Buffer()
        .write(varint(field << 3 | 2))
        .write(varint(value.length))
        .write(value)
        .readByteArray();
  }

  private static byte[] varint(long value) {
    Buffer buffer = new Buffer();
    while ((value & ~0x7FL) != 0) {
      buffer.writeByte((int) (value & 0x7F) | 0x80);
      value >>>= 7;
    }
    return buffer.writeByte((int) value).readByteArray();
  }

  private static byte[] hex(String hex) {
    if (hex.trim().isEmpty()) {
      return new byte[0];
    }
    String[] parts = hex.trim().split("\\s+");
    byte[] bytes = new byte[parts.length];
    for (int i = 0; i < parts.length; i++) {
      bytes[i] = (byte) Integer.parseInt(parts[i], 16);
    }
    return bytes;
  }

  @Nullable
  private static OtlpPartialSuccess read(byte[] body, Format format) {
    try {
      return OtlpPartialSuccess.read(response(body), format);
    } catch (OtlpResponseTooLargeException e) {
      throw new AssertionError(e);
    }
  }

  private static Response response(byte[] body, String header, String value) {
    return response(body).newBuilder().header(header, value).build();
  }

  private static Response response(byte[] body) {
    return new Response.Builder()
        .request(REQUEST)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(ResponseBody.create(MediaType.get("application/x-protobuf"), body))
        .build();
  }
}
