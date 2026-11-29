package datadog.communication.http;

import static datadog.communication.http.OkHttpUtils.gzippedMsgpackRequestBodyOf;
import static datadog.communication.http.OkHttpUtils.gzippedRequestBodyOf;
import static datadog.communication.http.OkHttpUtils.jsonRequestBodyOf;
import static datadog.communication.http.OkHttpUtils.msgpackRequestBodyOf;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okio.Buffer;
import org.junit.jupiter.api.BeforeAll;
import org.tabletest.junit.TableTest;

/**
 * Runs with {@code -Xcheck:jni}, which this module sets on its forked test task. Native calls then
 * work on copies of Java arrays, so a deflater handed the same array as input and output loses the
 * bytes it compressed: Okio's {@code GzipSink} did this when a segment it had returned to Okio's
 * pool came back as its output.
 */
class GzippedRequestBodyForkedTest {

  @BeforeAll
  static void runsWithJniChecks() {
    assertTrue(
        ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-Xcheck:jni"),
        "without -Xcheck:jni this test cannot fail");
  }

  @TableTest({
    "scenario                                  | body     ",
    "gzipped msgpack buffers                   | MSGPACK  ",
    "gzipped multipart body as coverage sends  | MULTIPART"
  })
  void gzippedBodyInflatesToTheBytesOfTheBodyItWraps(Body body) throws IOException {
    // payloads that compress to one to three Okio segments
    for (int size = 30_000; size <= 90_000; size += 2_000) {
      byte[] payload = coverageLike(size);
      byte[] expected = bytesOf(body.uncompressed(payload));

      Buffer gzipped = new Buffer();
      body.gzipped(payload).writeTo(gzipped);

      assertArrayEquals(expected, gunzip(gzipped.readByteArray()), "payload of " + size + " bytes");
    }
  }

  enum Body {
    MSGPACK,
    MULTIPART;

    RequestBody uncompressed(byte[] payload) {
      List<ByteBuffer> buffers = singletonList(ByteBuffer.wrap(payload));
      switch (this) {
        case MSGPACK:
          return msgpackRequestBodyOf(buffers);
        default:
          return new MultipartBody.Builder("boundary")
              .setType(MultipartBody.FORM)
              .addFormDataPart("coverage1", "coverage1.msgpack", msgpackRequestBodyOf(buffers))
              .addFormDataPart("event", "event.json", jsonRequestBodyOf("{}".getBytes(UTF_8)))
              .build();
      }
    }

    RequestBody gzipped(byte[] payload) {
      switch (this) {
        case MSGPACK:
          return gzippedMsgpackRequestBodyOf(singletonList(ByteBuffer.wrap(payload)));
        default:
          return gzippedRequestBodyOf(uncompressed(payload));
      }
    }
  }

  /** Bytes shaped like a coverage payload: repeated file names and sparse line bitmaps. */
  private static byte[] coverageLike(int size) {
    Random random = new Random(size);
    ByteArrayOutputStream out = new ByteArrayOutputStream(size + 256);
    while (out.size() < size) {
      byte[] name =
          ("src/main/java/io/netty/channel/epoll/Class" + random.nextInt(300) + ".java")
              .getBytes(UTF_8);
      out.write(0xd9);
      out.write(name.length);
      out.write(name, 0, name.length);
      int bitmapBytes = 8 + random.nextInt(64);
      out.write(0xc4);
      out.write(bitmapBytes);
      for (int i = 0; i < bitmapBytes; i++) {
        out.write(random.nextInt(3) == 0 ? random.nextInt(256) : 0);
      }
    }
    return Arrays.copyOf(out.toByteArray(), size);
  }

  private static byte[] bytesOf(RequestBody body) throws IOException {
    Buffer buffer = new Buffer();
    body.writeTo(buffer);
    return buffer.readByteArray();
  }

  private static byte[] gunzip(byte[] gzipped) throws IOException {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] chunk = new byte[8192];
      for (int read; (read = in.read(chunk)) > 0; ) {
        out.write(chunk, 0, read);
      }
      return out.toByteArray();
    }
  }
}
