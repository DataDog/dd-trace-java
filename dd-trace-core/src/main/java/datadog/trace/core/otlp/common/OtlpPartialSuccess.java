package datadog.trace.core.otlp.common;

import static datadog.trace.common.writer.RemoteApi.Response.failed;
import static datadog.trace.common.writer.RemoteApi.Response.partialSuccess;
import static datadog.trace.common.writer.RemoteApi.Response.success;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.squareup.moshi.JsonReader;
import datadog.logging.RatelimitedLogger;
import datadog.trace.common.writer.RemoteApi;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import okhttp3.HttpUrl;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.GzipSource;
import okio.Okio;
import okio.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@code partial_success} of an OTLP export response, read from the body of a successful
 * response.
 *
 * <p>Traces, metrics and logs share its layout: in protobuf, {@code Export*ServiceResponse} field 1
 * is {@code partial_success}, whose field 1 is the rejected count ({@code int64}) and field 2 the
 * {@code error_message}. In JSON, {@code partialSuccess} holds {@code rejectedSpans}, {@code
 * rejectedDataPoints} or {@code rejectedLogRecords}, and {@code errorMessage}.
 *
 * <p>Only rejected items make a partial success: a message alone is an OTLP warning, and a negative
 * count is invalid. An empty, malformed or undecodable body reads as no partial success, that is a
 * full success. Only a body over {@link #MAX_BODY_BYTES} fails the export, as OTLP requires.
 */
final class OtlpPartialSuccess {
  private static final Logger LOGGER = LoggerFactory.getLogger(OtlpPartialSuccess.class);
  /**
   * Separate from the senders' limiter, so recurring rejections can't hide export failures.
   */
  private static final RatelimitedLogger RATELIMITED_LOGGER =
      new RatelimitedLogger(LOGGER, 5, TimeUnit.MINUTES);
  /**
   * Separate again, so recurring rejections can't hide a discarded response, nor the reverse.
   */
  private static final RatelimitedLogger DISCARD_LOGGER =
      new RatelimitedLogger(LOGGER, 5, TimeUnit.MINUTES);
  /**
   * The most {@code error_message} characters logged, {@link #TRUNCATED} included.
   */
  static final int MAX_MESSAGE_CHARS = 256;
  /**
   * Ends a message cut to {@link #MAX_MESSAGE_CHARS}.
   */
  static final String TRUNCATED = "...";
  /**
   * The most body bytes read, after any decompression: OTLP's recommended default, and the default
   * limit of a receiver's responses. A larger body fails the export.
   */
  static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
  /**
   * The gRPC status a gRPC client reports for an oversized response.
   */
  private static final int GRPC_RESOURCE_EXHAUSTED = 8;
  private static final int GRPC_HEADER_BYTES = 5;
  /**
   * A protobuf tag is the field number shifted left by 3, then the 3-bit wire type.
   */
  private static final int TAG_TYPE_BITS = 3;
  private static final int WIRE_TYPE_MASK = (1 << TAG_TYPE_BITS) - 1;
  private static final int MAX_FIELD_NUMBER = (1 << 29) - 1;
  private static final int WIRE_VARINT = 0;
  private static final int WIRE_FIXED64 = 1;
  private static final int WIRE_LENGTH_DELIMITED = 2;
  private static final int WIRE_FIXED32 = 5;
  /**
   * {@code Export*ServiceResponse.partial_success}.
   */
  private static final int PARTIAL_SUCCESS_TAG = tag(1, WIRE_LENGTH_DELIMITED);
  /**
   * {@code rejected_spans}, {@code rejected_data_points} or {@code rejected_log_records}.
   */
  private static final int REJECTED_TAG = tag(1, WIRE_VARINT);
  /**
   * {@code error_message}.
   */
  private static final int ERROR_MESSAGE_TAG = tag(2, WIRE_LENGTH_DELIMITED);

  /**
   * How an export response body is encoded.
   */
  enum Format {
    PROTOBUF,
    JSON,
    /**
     * A gRPC length-prefixed protobuf message.
     */
    GRPC
  }

  /**
   * The rejected count, always positive.
   */
  final long rejected;
  /**
   * The receiver's {@code error_message}, made safe to log (see {@link #loggable}); null if none.
   */
  @Nullable
  final String errorMessage;

  OtlpPartialSuccess(long rejected, @Nullable String errorMessage) {
    this.rejected = rejected;
    this.errorMessage = loggable(errorMessage);
  }

  /**
   * The result of a successful send: a partial success, logged as a rate-limited warning, when the
   * receiver rejected items; a non-retryable failure when the body is over {@link #MAX_BODY_BYTES};
   * otherwise a full success.
   */
  static RemoteApi.Response successResponse(okhttp3.Response response, Format format) {
    OtlpPartialSuccess partial;
    try {
      partial = read(response, format);
    } catch (OtlpResponseTooLargeException e) {
      DISCARD_LOGGER.warn(
          "Discarded the OTLP export response from {}: {}",
          loggableUrl(response),
          e.getMessage()
      );
      if (format == Format.GRPC) {
        // as a gRPC client reports it, so error.type matches other gRPC exporters
        return failed(
            new OtlpGrpcStatusException(
                GRPC_RESOURCE_EXHAUSTED,
                "gRPC status " + GRPC_RESOURCE_EXHAUSTED + ": " + e.getMessage()
            )
        );
      }
      return failed(response.code(), e);
    }
    if (partial == null) {
      return success(response.code());
    }
    if (partial.errorMessage == null) {
      RATELIMITED_LOGGER.warn(
          "OTLP export to {} partially succeeded, {} items rejected",
          loggableUrl(response),
          partial.rejected
      );
    } else {
      RATELIMITED_LOGGER.warn(
          "OTLP export to {} partially succeeded, {} items rejected: {}",
          loggableUrl(response),
          partial.rejected,
          partial.errorMessage
      );
    }
    return partialSuccess(response.code(), partial.rejected);
  }

  /**
   * The request URL without the user info, query and fragment, which may hold credentials, as
   * {@code OtelStartupLogSettingsWriter} logs the endpoint.
   */
  static HttpUrl loggableUrl(okhttp3.Response response) {
    return response
      .request()
      .url()
      .newBuilder()
      .username("")
      .password("")
      .query(null)
      .fragment(null)
      .build();
  }

  /**
   * Null for a missing or empty message. Otherwise at most {@link #MAX_MESSAGE_CHARS}, ending in
   * {@link #TRUNCATED} when cut, with characters {@linkplain #isUnsafeToLog unsafe to log} as
   * spaces: the receiver chooses this text, and it must stay one short log line.
   */
  @Nullable
  static String loggable(@Nullable String message) {
    if (message == null || message.isEmpty()) {
      return null;
    }
    boolean truncated = message.length() > MAX_MESSAGE_CHARS;
    int length = message.length();
    if (truncated) {
      // leave room for the suffix
      length = MAX_MESSAGE_CHARS - TRUNCATED.length();
      if (Character.isHighSurrogate(message.charAt(length - 1))) {
        // don't split a surrogate pair
        length--;
      }
    }
    StringBuilder loggable = new StringBuilder(MAX_MESSAGE_CHARS);
    for (int i = 0; i < length; i++) {
      char c = message.charAt(i);
      loggable.append(isUnsafeToLog(c) ? ' ' : c);
    }
    if (truncated) {
      loggable.append(TRUNCATED);
    }
    return loggable.toString();
  }

  /**
   * Control characters, line and paragraph separators, and format characters such as bidi
   * overrides: some log viewers break lines or reorder text on them.
   */
  private static boolean isUnsafeToLog(char c) {
    if (Character.isISOControl(c)) {
      return true;
    }
    int type = Character.getType(c);
    return type == Character.LINE_SEPARATOR
        || type == Character.PARAGRAPH_SEPARATOR
        || type == Character.FORMAT;
  }

  /**
   * Reads the partial success of a successful response, or returns null when nothing was rejected
   * or the body can't be read.
   *
   * @throws OtlpResponseTooLargeException when the body is over {@link #MAX_BODY_BYTES}
   */
  @Nullable
  static OtlpPartialSuccess read(okhttp3.Response response, Format format)
      throws OtlpResponseTooLargeException {
    try {
      // a gRPC body also holds the 5-byte message prefix, and OTLP's limit is on the message
      long limit = format == Format.GRPC ? MAX_BODY_BYTES + GRPC_HEADER_BYTES : MAX_BODY_BYTES;
      Buffer body = readBody(response, limit);
      if (body == null || body.size() == 0) {
        return null;
      }
      switch (format) {
        case JSON:
          return decodeJson(body);
        case GRPC:
          byte[] message = grpcMessage(body, response.header("grpc-encoding"));
          return message == null ? null : decodeProtobuf(message);
        default:
          return decodeProtobuf(body.readByteArray());
      }
    } catch (OtlpResponseTooLargeException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      // not the throwable: Moshi's messages quote the receiver's values, so they get loggable() too
      LOGGER.debug(
          "Ignoring unreadable OTLP export response from {}: {}: {}",
          loggableUrl(response),
          e.getClass().getName(),
          loggable(e.getMessage())
      );
      return null;
    }
  }

  /**
   * The body, or null when it's empty or compressed. The senders ask for {@code Accept-Encoding:
   * identity}, so a compressed body is one the receiver sent anyway.
   *
   * <p>The read gets one overall deadline of the read timeout, or any earlier deadline: the read
   * timeout alone restarts with every byte, so a receiver trickling bytes could hold the exporting
   * thread until {@link #MAX_BODY_BYTES}. Past the deadline the read fails, a full success.
   *
   * @throws OtlpResponseTooLargeException when it's over {@code limit} bytes
   */
  @Nullable
  private static Buffer readBody(okhttp3.Response response, long limit) throws IOException {
    String encoding = response.header("Content-Encoding");
    if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim())) {
      LOGGER.debug("Ignoring OTLP export response with Content-Encoding {}", encoding);
      return null;
    }
    ResponseBody body = response.body();
    if (body == null || body.contentLength() == 0) {
      // the usual protobuf full success
      return null;
    }
    if (body.contentLength() > limit) {
      throw new OtlpResponseTooLargeException(
          // declared too large: don't read it
          "OTLP export response of " + body.contentLength() + " bytes"
      );
    }
    BufferedSource source = body.source();
    Timeout timeout = source.timeout();
    boolean hadDeadline = timeout.hasDeadline();
    long previousDeadline = hadDeadline ? timeout.deadlineNanoTime() : 0;
    long readTimeoutNanos = timeout.timeoutNanos();
    if (readTimeoutNanos > 0) {
      long deadline = System.nanoTime() + readTimeoutNanos;
      if (!hadDeadline || deadline - previousDeadline < 0) {
        timeout.deadlineNanoTime(deadline);
      }
    }
    try {
      return readCapped(source, limit);
    } finally {
      // the connection may be reused
      if (hadDeadline) {
        timeout.deadlineNanoTime(previousDeadline);
      } else {
        timeout.clearDeadline();
      }
    }
  }

  /**
   * Reads the whole source into a buffer of its own.
   *
   * @throws OtlpResponseTooLargeException when it holds more than {@code limit} bytes
   */
  private static Buffer readCapped(BufferedSource source, long limit) throws IOException {
    if (source.request(limit + 1)) {
      throw new OtlpResponseTooLargeException(
          "OTLP export response over " + MAX_BODY_BYTES + " bytes"
      );
    }
    Buffer read = new Buffer();
    // moves the segments, without copying
    source.getBuffer().readAll(read);
    return read;
  }

  /**
   * The message of a gRPC length-prefixed body (a compressed flag byte, then a 4-byte big-endian
   * length), decompressed when it's gzip; null when it's compressed some other way.
   */
  @Nullable
  static byte[] grpcMessage(Buffer body, @Nullable String grpcEncoding) throws IOException {
    if (body.size() < GRPC_HEADER_BYTES) {
      throw new IOException("Truncated gRPC message header");
    }
    int flag = body.readByte();
    // unsigned, big-endian
    long length = body.readInt() & 0xFFFFFFFFL;
    if (length > body.size()) {
      throw new IOException("Truncated gRPC message");
    }
    if (flag == 0) {
      return body.readByteArray(length);
    }
    if (flag != 1) {
      throw new IOException("Invalid gRPC compressed flag " + flag);
    }
    if (grpcEncoding == null || !"gzip".equalsIgnoreCase(grpcEncoding.trim())) {
      LOGGER.debug("Ignoring OTLP export response with grpc-encoding {}", grpcEncoding);
      return null;
    }
    Buffer message = new Buffer();
    // moves the segments, without copying
    message.write(body, length);
    try (BufferedSource gunzipped = Okio.buffer(new GzipSource(message))) {
      return readCapped(gunzipped, MAX_BODY_BYTES).readByteArray();
    }
  }

  /**
   * Decodes field 1 ({@code partial_success}) of an {@code Export*ServiceResponse}.
   */
  @Nullable
  static OtlpPartialSuccess decodeProtobuf(byte[] bytes) throws IOException {
    ProtoReader response = new ProtoReader(bytes, 0, bytes.length);
    long rejected = 0;
    String errorMessage = null;
    while (response.hasMore()) {
      int tag = response.readTag();
      if (tag != PARTIAL_SUCCESS_TAG) {
        response.skip(wireType(tag));
        continue;
      }
      // repeated occurrences of a message field merge, and the last scalar value wins
      int length = response.readLength();
      ProtoReader partialSuccess = new ProtoReader(bytes, response.pos, response.pos + length);
      response.pos += length;
      while (partialSuccess.hasMore()) {
        int field = partialSuccess.readTag();
        if (field == REJECTED_TAG) {
          rejected = partialSuccess.readVarint();
        } else if (field == ERROR_MESSAGE_TAG) {
          int messageLength = partialSuccess.readLength();
          errorMessage = new String(bytes, partialSuccess.pos, messageLength, UTF_8);
          partialSuccess.pos += messageLength;
        } else {
          partialSuccess.skip(wireType(field));
        }
      }
    }
    return rejected > 0 ? new OtlpPartialSuccess(rejected, errorMessage) : null;
  }

  /**
   * Decodes {@code partialSuccess} of a JSON export response. The rejected count is an {@code
   * int64}, which proto JSON writes as a string; a number is accepted too.
   */
  @Nullable
  static OtlpPartialSuccess decodeJson(Buffer body) throws IOException {
    try (JsonReader reader = JsonReader.of(body)) {
      long rejected = 0;
      String errorMessage = null;
      reader.beginObject();
      while (reader.hasNext()) {
        String name = reader.nextName();
        if (!"partialSuccess".equals(name) || reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
          reader.skipValue();
          continue;
        }
        reader.beginObject();
        while (reader.hasNext()) {
          String field = reader.nextName();
          if (reader.peek() == JsonReader.Token.NULL) {
            reader.skipValue();
          } else if (isRejectedCount(field)) {
            // accepts a number or a numeric string
            rejected = reader.nextLong();
          } else if ("errorMessage".equals(field)) {
            errorMessage = reader.nextString();
          } else {
            reader.skipValue();
          }
        }
        reader.endObject();
      }
      reader.endObject();
      return rejected > 0 ? new OtlpPartialSuccess(rejected, errorMessage) : null;
    }
  }

  private static int tag(int fieldNumber, int wireType) {
    return fieldNumber << TAG_TYPE_BITS | wireType;
  }

  private static int wireType(int tag) {
    return tag & WIRE_TYPE_MASK;
  }

  /**
   * OTLP/JSON uses lowerCamelCase keys only, so the proto field names aren't accepted.
   */
  private static boolean isRejectedCount(String name) {
    return "rejectedSpans".equals(name)
        || "rejectedDataPoints".equals(name)
        || "rejectedLogRecords".equals(name);
  }

  /**
   * Reads protobuf wire format from {@code bytes[pos..limit)}.
   */
  private static final class ProtoReader {
    private final byte[] bytes;
    private final int limit;
    int pos;

    ProtoReader(byte[] bytes, int pos, int limit) {
      this.bytes = bytes;
      this.pos = pos;
      this.limit = limit;
    }

    boolean hasMore() {
      return pos < limit;
    }

    int readTag() throws IOException {
      long tag = readVarint();
      long fieldNumber = tag >>> TAG_TYPE_BITS;
      if (fieldNumber == 0 || fieldNumber > MAX_FIELD_NUMBER) {
        throw new IOException("Invalid protobuf tag " + tag);
      }
      return (int) tag;
    }

    long readVarint() throws IOException {
      long value = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (pos >= limit) {
          throw new IOException("Truncated protobuf varint");
        }
        byte b = bytes[pos++];
        value |= (long) (b & 0x7F) << shift;
        if (b >= 0) {
          return value;
        }
      }
      throw new IOException("Malformed protobuf varint");
    }

    /**
     * Reads a length prefix that fits in what's left.
     */
    int readLength() throws IOException {
      long length = readVarint();
      if (length < 0 || length > limit - pos) {
        throw new IOException("Truncated protobuf field of length " + length);
      }
      return (int) length;
    }

    void skip(int wireType) throws IOException {
      switch (wireType) {
        case WIRE_VARINT:
          readVarint();
          return;
        case WIRE_FIXED64:
          advance(8);
          return;
        case WIRE_LENGTH_DELIMITED:
          // before reading pos: the prefix moves it
          int length = readLength();
          pos += length;
          return;
        case WIRE_FIXED32:
          advance(4);
          return;
        default:
          // groups are deprecated and unused by OTLP
          throw new IOException("Unsupported protobuf wire type " + wireType);
      }
    }

    private void advance(int count) throws IOException {
      if (count > limit - pos) {
        throw new IOException("Truncated protobuf field");
      }
      pos += count;
    }
  }
}
