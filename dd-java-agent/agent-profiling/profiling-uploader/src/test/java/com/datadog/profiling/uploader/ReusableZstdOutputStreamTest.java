package com.datadog.profiling.uploader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.profiling.RecordingInputStream;
import io.airlift.compress.zstd.ZstdInputStream;
import io.airlift.compress.zstd.ZstdOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import okio.BufferedSink;
import okio.Okio;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReusableZstdOutputStreamTest {
  private static byte[] recordingData;

  @BeforeAll
  static void setupAll() throws Exception {
    try (InputStream in =
        ReusableZstdOutputStreamTest.class.getResourceAsStream("/test-recording.jfr")) {
      recordingData = IOUtils.toByteArray(in);
    }
  }

  @BeforeEach
  void resetPool() {
    ReusableZstdOutputStream.clearPoolForTesting();
  }

  @Test
  void reuseIsSupported() {
    assertTrue(ReusableZstdOutputStream.isReuseSupported());
    assertThrows(
        NoSuchFieldException.class,
        () ->
            ReusableZstdOutputStream.FieldHandles.declaredField(
                ZstdOutputStream.class, "closed", int.class, true));
    assertThrows(
        NoSuchFieldException.class,
        () ->
            ReusableZstdOutputStream.FieldHandles.declaredField(
                ZstdOutputStream.class, "context", null, true));
  }

  @Test
  void matchesFreshZstdOutputStreamAcrossDiversePayloads() throws IOException {
    // Include payloads spanning all internal regimes:
    // - empty (0 B)
    // - tiny (37 B)
    // - Huffman-rich skewed literals (~512 B) that would trigger treeless literals if Huffman state
    //   leaked across frames
    // - real JFR recording
    // - > 1 MiB (exceeds windowSize = 1 MiB, advancing BlockCompressionState.windowBaseOffset)
    // - > 4 MiB (exceeds maxBufferSize = 4 MiB, triggering compressIfNecessary + slideWindow)
    // - followed by small, skewed, JFR, and > 1 MiB payloads again to verify complete reset
    byte[] empty = new byte[0];
    byte[] tiny = generateStructuredBytes(37, 1);
    byte[] skewedA = generateSkewedBytes(600, 2);
    byte[] skewedB = generateSkewedBytes(600, 3);
    byte[] overWindow = generateStructuredBytes(1_500_000, 4);
    byte[] overMaxBuffer = generateStructuredBytes(4_500_000, 5);
    byte[] postSlideMedium = generateStructuredBytes(1_200_000, 6);

    byte[][] payloads = {
      empty,
      tiny,
      skewedA,
      skewedB,
      recordingData,
      overWindow,
      skewedB,
      overMaxBuffer,
      empty,
      tiny,
      recordingData,
      postSlideMedium
    };

    for (byte[] payload : payloads) {
      byte[] expected = compressFresh(payload);
      byte[] actual = compressReusable(payload);
      assertArrayEquals(expected, actual);
      assertArrayEquals(payload, decompress(actual));
    }
  }

  @Test
  void singleByteWritesAndFlushMatchFreshStream() throws IOException {
    byte[] payload = generateSkewedBytes(512, 42);
    byte[] expected = compressFresh(payload);

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (OutputStream out = ReusableZstdOutputStream.create(baos)) {
      for (byte b : payload) {
        out.write(b & 0xFF);
      }
      out.flush();
    }
    byte[] actual = baos.toByteArray();
    assertArrayEquals(expected, actual);
    assertArrayEquals(payload, decompress(actual));
  }

  @Test
  void closedStreamRejectsWritesAndDoubleCloseIsIdempotent() throws IOException {
    ByteArrayOutputStream firstOut = new ByteArrayOutputStream();
    OutputStream first = ReusableZstdOutputStream.create(firstOut);
    first.write(recordingData);
    first.close();

    // Acquire the pooled state for a second upload before calling close() again on the first
    ByteArrayOutputStream secondOut = new ByteArrayOutputStream();
    OutputStream second = ReusableZstdOutputStream.create(secondOut);
    second.write(recordingData, 0, recordingData.length / 2);

    // Double close and flush on first stream must be safe no-ops and not affect second stream
    first.close();
    first.flush();
    assertThrows(IOException.class, () -> first.write(1));
    assertThrows(IOException.class, () -> first.write(new byte[4], 0, 4));

    second.write(
        recordingData, recordingData.length / 2, recordingData.length - recordingData.length / 2);
    second.close();

    assertArrayEquals(compressFresh(recordingData), firstOut.toByteArray());
    assertArrayEquals(compressFresh(recordingData), secondOut.toByteArray());
  }

  @Test
  void ioExceptionOnCloseDoesNotPoisonPool() throws IOException {
    // Seed pool once
    assertArrayEquals(compressFresh(recordingData), compressReusable(recordingData));

    OutputStream failingOnClose =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("sink write failed");
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("sink write failed");
          }
        };

    OutputStream broken = ReusableZstdOutputStream.create(failingOnClose);
    broken.write(recordingData);
    assertThrows(IOException.class, broken::close);

    // Subsequent compression must succeed and match fresh output bit-for-bit
    byte[] recovered = compressReusable(recordingData);
    assertArrayEquals(compressFresh(recordingData), recovered);
    assertArrayEquals(recordingData, decompress(recovered));
  }

  @Test
  void ioExceptionOnWriteDoesNotPoisonPool() throws IOException {
    byte[] overMaxBuffer = generateStructuredBytes(4_500_000, 99);
    OutputStream failingMidStream =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("mid-stream write failure");
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("mid-stream write failure");
          }
        };

    OutputStream broken = ReusableZstdOutputStream.create(failingMidStream);
    assertThrows(IOException.class, () -> broken.write(overMaxBuffer));
    assertThrows(IOException.class, broken::close);

    // Also test single-byte write failure when buffer reaches maxBufferSize (4 MiB)
    OutputStream brokenSingle = ReusableZstdOutputStream.create(failingMidStream);
    byte[] almostFull = generateStructuredBytes(4 * 1024 * 1024 - 1, 100);
    brokenSingle.write(almostFull);
    assertThrows(IOException.class, () -> brokenSingle.write(0x42));
    assertThrows(IOException.class, brokenSingle::close);

    // Pool must remain clean
    assertArrayEquals(compressFresh(recordingData), compressReusable(recordingData));
  }

  @Test
  void concurrentUploadsProduceValidIndependentFrames() throws Exception {
    int threads = 4;
    int iterationsPerThread = 8;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Void>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final int threadId = t;
        Callable<Void> task =
            () -> {
              for (int i = 0; i < iterationsPerThread; i++) {
                byte[] input =
                    (i % 2 == 0)
                        ? recordingData
                        : generateStructuredBytes(
                            64 * 1024 + (threadId * 1000 + i * 137), threadId * 31 + i);
                byte[] expected = compressFresh(input);

                CompressingRequestBody body =
                    new CompressingRequestBody(
                        CompressionType.ZSTD,
                        () -> new RecordingInputStream(new ByteArrayInputStream(input)));
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (BufferedSink sink = Okio.buffer(Okio.sink(baos))) {
                  body.writeTo(sink);
                }
                byte[] actual = baos.toByteArray();
                assertArrayEquals(expected, actual);
                assertArrayEquals(input, decompress(actual));
              }
              return null;
            };
        futures.add(executor.submit(task));
      }
      for (Future<Void> f : futures) {
        f.get();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  private static byte[] compressFresh(byte[] input) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZstdOutputStream zstd = new ZstdOutputStream(baos)) {
      zstd.write(input);
    }
    return baos.toByteArray();
  }

  private static byte[] compressReusable(byte[] input) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (OutputStream zstd = ReusableZstdOutputStream.create(baos)) {
      zstd.write(input);
    }
    return baos.toByteArray();
  }

  private static byte[] decompress(byte[] compressed) throws IOException {
    try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
      return IOUtils.toByteArray(in);
    }
  }

  private static byte[] generateStructuredBytes(int size, long seed) {
    Random random = new Random(seed);
    byte[] data = new byte[size];
    byte[] phrase = new byte[64];
    random.nextBytes(phrase);
    for (int i = 0; i < size; i++) {
      if ((i & 0xFF) < 192) {
        data[i] = phrase[i % phrase.length];
      } else {
        data[i] = (byte) random.nextInt(256);
      }
    }
    return data;
  }

  private static byte[] generateSkewedBytes(int size, long seed) {
    Random random = new Random(seed);
    byte[] data = new byte[size];
    for (int i = 0; i < size; i++) {
      int r = random.nextInt(100);
      if (r < 60) {
        data[i] = (byte) ('a' + (i % 4));
      } else if (r < 90) {
        data[i] = (byte) ('e' + random.nextInt(8));
      } else {
        data[i] = (byte) random.nextInt(64);
      }
    }
    return data;
  }
}
