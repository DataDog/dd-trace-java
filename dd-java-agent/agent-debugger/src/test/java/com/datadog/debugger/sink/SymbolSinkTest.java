package com.datadog.debugger.sink;

import static com.datadog.debugger.sink.SymbolSink.MAX_ENQUEUE_RETRIES;
import static com.datadog.debugger.sink.SymbolSink.MAX_SYMDB_UPLOAD_SIZE;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datadog.debugger.symbol.Scope;
import com.datadog.debugger.symbol.ScopeType;
import com.datadog.debugger.uploader.BatchUploader;
import com.datadog.debugger.util.MoshiHelper;
import datadog.trace.api.Config;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import okhttp3.MediaType;
import okio.Okio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SymbolSinkTest {

  @Test
  public void testSimpleFlush() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.getVersion()).thenReturn("1.0.0");
    when(config.getRuntimeId()).thenReturn("test-runtime");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE);
    symbolSink.addScope(Scope.builder(ScopeType.JAR, null, 0, 0).build());
    symbolSink.flush();
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    BatchUploader.MultiPartContent eventContent = symbolUploaderMock.multiPartContents.get(0);
    assertEquals("event", eventContent.getPartName());
    assertEquals("event.json", eventContent.getFileName());
    String strEventContent = new String(eventContent.getContent());
    assertTrue(strEventContent.contains("\"ddsource\": \"dd_debugger\""));
    assertTrue(strEventContent.contains("\"service\": \"service1\""));
    assertTrue(strEventContent.contains("\"version\": \"1.0.0\""));
    assertTrue(strEventContent.contains("\"language\": \"java\""));
    assertTrue(strEventContent.contains("\"runtimeId\": \"test-runtime\""));
    assertTrue(strEventContent.contains("\"type\": \"symdb\""));
    assertTrue(strEventContent.contains("\"uploadId\":"));
    assertTrue(strEventContent.contains("\"batchNum\": 1"));
    assertTrue(strEventContent.contains("\"final\": false"));
    assertTrue(strEventContent.contains("\"attachmentSize\":"));
    BatchUploader.MultiPartContent symbolContent = symbolUploaderMock.multiPartContents.get(1);
    assertEquals("file", symbolContent.getPartName());
    assertEquals("file.json", symbolContent.getFileName());
    String fileContent = new String(symbolContent.getContent());
    assertTrue(fileContent.contains("\"language\":\"JAVA\""));
    assertTrue(fileContent.contains("\"scopes\":["));
    assertTrue(fileContent.contains("\"service\":\"service1\""));
    assertTrue(fileContent.contains("\"version\":\"1.0.0\""));
    assertTrue(fileContent.contains("\"upload_id\":"));
    assertTrue(fileContent.contains("\"batch_num\":1"));
    assertTrue(fileContent.contains("\"final\":false"));
  }

  @Test
  public void testMultiScopeFlush() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE);
    symbolSink.addScope(Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0).build());
    symbolSink.addScope(Scope.builder(ScopeType.JAR, "jar2.jar", 0, 0).build());
    symbolSink.flush();
    // only 1 request because we are batching the scopes
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    String strContent = assertMultipartContent(symbolUploaderMock, 0);
    assertTrue(strContent.contains("\"source_file\":\"jar1.jar\""));
    assertTrue(strContent.contains("\"source_file\":\"jar2.jar\""));
  }

  @Test
  public void testQueueFull() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE);
    for (int i = 0; i < SymbolSink.CAPACITY; i++) {
      symbolSink.addScope(Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0).build());
    }
    assertEquals(0, symbolUploaderMock.multiPartContents.size());
    // implicit flush because Q is full
    symbolSink.addScope(Scope.builder(ScopeType.JAR, "jar2.jar", 0, 0).build());
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    assertTrue(
        new String(symbolUploaderMock.multiPartContents.get(1).getContent())
            .contains("\"source_file\":\"jar1.jar\""));
    symbolSink.flush();
    assertEquals(4, symbolUploaderMock.multiPartContents.size());
    assertTrue(
        new String(symbolUploaderMock.multiPartContents.get(3).getContent())
            .contains("\"source_file\":\"jar2.jar\""));
  }

  @Test
  public void flushWhenQueuedSizeLimitReached() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    Scope jarScope = Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0).build();
    int scopeSize = MoshiHelper.createMoshiSymbol().adapter(Scope.class).toJson(jarScope).length();
    // limit reached when the 3rd scope is enqueued
    SymbolSink symbolSink =
        new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE, scopeSize * 3L);
    symbolSink.addScope(jarScope);
    symbolSink.addScope(jarScope);
    assertEquals(0, symbolUploaderMock.multiPartContents.size());
    // implicit flush because queued size limit is reached
    symbolSink.addScope(jarScope);
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    // queued size is reset after the flush
    symbolSink.addScope(jarScope);
    symbolSink.addScope(jarScope);
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    symbolSink.addScope(jarScope);
    assertEquals(4, symbolUploaderMock.multiPartContents.size());
  }

  @Test
  public void splitByJarScopes() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, 1024);
    final int NUM_JAR_SCOPES = 10;
    for (int i = 0; i < NUM_JAR_SCOPES; i++) {
      symbolSink.addScope(
          Scope.builder(ScopeType.JAR, "jar" + i + ".jar", 0, 0)
              .scopes(singletonList(Scope.builder(ScopeType.CLASS, "class" + i, 0, 0).build()))
              .build());
    }
    symbolSink.flush();
    // split upload request per jar scope
    assertEquals(NUM_JAR_SCOPES * 2, symbolUploaderMock.multiPartContents.size());
    for (int i = 0; i < NUM_JAR_SCOPES * 2; i += 2) {
      String strContent = assertMultipartContent(symbolUploaderMock, i);
      assertTrue(strContent.contains("\"source_file\":\"jar" + (i / 2) + ".jar\""));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void preSerializedScopesProduceValidJson(boolean compressed) throws IOException {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(compressed);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE);
    symbolSink.addScope(
        Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0)
            .scopes(singletonList(Scope.builder(ScopeType.CLASS, "class1", 1, 2).build()))
            .build());
    symbolSink.addScope(Scope.builder(ScopeType.JAR, "jar2.jar", 0, 0).build());
    symbolSink.flush();
    assertEquals(2, symbolUploaderMock.multiPartContents.size());
    byte[] content = symbolUploaderMock.multiPartContents.get(1).getContent();
    Map<String, Object> json =
        MoshiHelper.createGenericAdapter()
            .fromJson(
                Okio.buffer(
                    Okio.source(
                        compressed
                            ? new GZIPInputStream(new ByteArrayInputStream(content))
                            : new ByteArrayInputStream(content))));
    assertEquals("service1", json.get("service"));
    assertEquals("JAVA", json.get("language"));
    List<Map<String, Object>> jarScopes = (List<Map<String, Object>>) json.get("scopes");
    assertEquals(2, jarScopes.size());
    assertEquals("jar1.jar", jarScopes.get(0).get("source_file"));
    assertEquals("jar2.jar", jarScopes.get(1).get("source_file"));
    List<Map<String, Object>> classScopes =
        (List<Map<String, Object>>) jarScopes.get(0).get("scopes");
    assertEquals(1, classScopes.size());
    assertEquals("class1", classScopes.get(0).get("source_file"));
    assertEquals("CLASS", classScopes.get(0).get("scope_type"));
    assertEquals(1, symbolSink.getStats().getTotalClassScopes());
  }

  @Test
  public void statsCountFilteredClasses() {
    SymbolSink.Stats stats = new SymbolSink.Stats();
    stats.updateFilteredClasses(1);
    stats.updateFilteredClasses(2);
    assertEquals(3, stats.getTotalFilteredClasses());
    assertEquals(
        "Stats{totalClassScopes=0, totalSize=0, totalFilteredClasses=3}", stats.toString());
  }

  @Test
  public void statsConcurrentUpdates() throws Exception {
    SymbolSink.Stats stats = new SymbolSink.Stats();
    int threads = 8;
    int iterations = 10_000;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    try {
      for (int i = 0; i < threads; i++) {
        executor.submit(() -> {
          start.await();
          for (int j = 0; j < iterations; j++) {
            stats.updateClassScopes(1);
            stats.updateSize(2);
            stats.updateFilteredClasses(1);
          }
          return null;
        });
      }
      start.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }
    assertEquals((long) threads * iterations, stats.getTotalClassScopes());
    assertEquals(2L * threads * iterations, stats.getTotalSize());
    assertEquals((long) threads * iterations, stats.getTotalFilteredClasses());
  }

  @Test
  public void enqueueFailsAfterMaxRetries() {
    AtomicInteger flushCount = new AtomicInteger();
    SymbolSink symbolSink =
        new SymbolSink(mockConfig(), new SymbolUploaderMock(), MAX_SYMDB_UPLOAD_SIZE) {
          @Override
          public void flush() {
            flushCount.incrementAndGet();
          }
        };
    fillQueue(symbolSink);
    long classScopesBefore = symbolSink.getStats().getTotalClassScopes();
    flushCount.set(0);
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> symbolSink.addScope(jarScopeWithClass()));
    assertTrue(ex.getMessage().contains(MAX_ENQUEUE_RETRIES + " retries"));
    assertEquals(MAX_ENQUEUE_RETRIES, flushCount.get());
    // dropped scope is not counted
    assertEquals(classScopesBefore, symbolSink.getStats().getTotalClassScopes());
  }

  @Test
  public void enqueueSucceedsOnLastRetry() {
    AtomicInteger flushCount = new AtomicInteger();
    AtomicInteger drainOnFlush = new AtomicInteger(Integer.MAX_VALUE);
    SymbolSink symbolSink =
        new SymbolSink(mockConfig(), new SymbolUploaderMock(), MAX_SYMDB_UPLOAD_SIZE) {
          @Override
          public void flush() {
            if (flushCount.incrementAndGet() == drainOnFlush.get()) {
              super.flush();
            }
          }
        };
    fillQueue(symbolSink);
    long classScopesBefore = symbolSink.getStats().getTotalClassScopes();
    flushCount.set(0);
    drainOnFlush.set(MAX_ENQUEUE_RETRIES);
    assertDoesNotThrow(() -> symbolSink.addScope(jarScopeWithClass()));
    assertEquals(MAX_ENQUEUE_RETRIES, flushCount.get());
    assertEquals(classScopesBefore + 1, symbolSink.getStats().getTotalClassScopes());
  }

  private static Config mockConfig() {
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.getVersion()).thenReturn("1.0.0");
    when(config.getRuntimeId()).thenReturn("test-runtime");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    return config;
  }

  private static Scope jarScopeWithClass() {
    return Scope.builder(ScopeType.JAR, "jar.jar", 0, 0)
        .name("jar.jar")
        .scopes(
            new ArrayList<>(singletonList(Scope.builder(ScopeType.CLASS, "class1", 0, 0).build())))
        .build();
  }

  private static void fillQueue(SymbolSink symbolSink) {
    for (int i = 0; i < SymbolSink.CAPACITY; i++) {
      symbolSink.addScope(jarScopeWithClass());
    }
  }

  @Test
  public void splitTooManyJarScopes() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, 4096);
    final int NUM_JAR_SCOPES = 21;
    for (int i = 0; i < NUM_JAR_SCOPES; i++) {
      symbolSink.addScope(
          Scope.builder(ScopeType.JAR, "jar" + i + ".jar", 0, 0)
              .scopes(singletonList(Scope.builder(ScopeType.CLASS, "class" + i, 0, 0).build()))
              .build());
    }
    symbolSink.flush();
    // split upload request per half jar scopes
    assertEquals(2 * 2, symbolUploaderMock.multiPartContents.size());
    String strContent1 = assertMultipartContent(symbolUploaderMock, 0);
    assertTrue(strContent1.contains("\"source_file\":\"jar0.jar\""));
    assertTrue(strContent1.contains("\"source_file\":\"jar9.jar\""));
    String strContent2 = assertMultipartContent(symbolUploaderMock, 2);
    assertTrue(strContent2.contains("\"source_file\":\"jar10.jar\""));
    assertTrue(strContent2.contains("\"source_file\":\"jar20.jar\""));
  }

  @Test
  public void splitByClassScopes() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, 1024);
    final int NUM_CLASS_SCOPES = 10;
    List<Scope> classScopes = new ArrayList<>();
    for (int i = 0; i < NUM_CLASS_SCOPES; i++) {
      classScopes.add(
          Scope.builder(ScopeType.CLASS, "class" + i, 0, 0)
              .scopes(
                  Collections.singletonList(
                      Scope.builder(ScopeType.METHOD, "class" + i, 0, 0)
                          .name("method" + i)
                          .build()))
              .build());
    }
    symbolSink.addScope(
        Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0)
            .name("jar1.jar")
            .scopes(classScopes)
            .build());
    symbolSink.flush();
    // split upload request per jar scope
    final int EXPECTED_REQUESTS = 4;
    assertEquals(EXPECTED_REQUESTS * 2, symbolUploaderMock.multiPartContents.size());
    List<List<String>> expectedSourceFiles =
        Arrays.asList(
            Arrays.asList("class0", "class1"),
            Arrays.asList("class2", "class3", "class4"),
            Arrays.asList("class5", "class6"),
            Arrays.asList("class7", "class8", "class9"));
    for (int i = 0; i < EXPECTED_REQUESTS * 2; i += 2) {
      String strContent = assertMultipartContent(symbolUploaderMock, i);
      for (String sourceFile : expectedSourceFiles.get(i / 2)) {
        assertTrue(strContent.contains("\"source_file\":\"" + sourceFile + "\""));
      }
    }
  }

  @Test
  public void splitByClassScopesImpossible() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, 1);
    final int NUM_CLASS_SCOPES = 10;
    List<Scope> classScopes = new ArrayList<>();
    for (int i = 0; i < NUM_CLASS_SCOPES; i++) {
      classScopes.add(
          Scope.builder(ScopeType.CLASS, "class" + i, 0, 0)
              .scopes(
                  Collections.singletonList(
                      Scope.builder(ScopeType.METHOD, "class" + i, 0, 0)
                          .name("method" + i)
                          .build()))
              .build());
    }
    symbolSink.addScope(
        Scope.builder(ScopeType.JAR, "jar1.jar", 0, 0)
            .name("jar1.jar")
            .scopes(classScopes)
            .build());
    symbolSink.flush();
    // no request to upload because we cannot split the jar scope
    assertTrue(symbolUploaderMock.multiPartContents.isEmpty());
  }

  @Test
  public void maxCompressedAndSplit() {
    SymbolUploaderMock symbolUploaderMock = new SymbolUploaderMock();
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(true);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, 512);
    final int NUM_JAR_SCOPES = 100;
    for (int i = 0; i < NUM_JAR_SCOPES; i++) {
      symbolSink.addScope(
          Scope.builder(ScopeType.JAR, "jar" + i + ".jar", 0, 0)
              .scopes(singletonList(Scope.builder(ScopeType.CLASS, "class" + i, 0, 0).build()))
              .build());
    }
    symbolSink.flush();
    int total = symbolUploaderMock.multiPartContents.size();
    assertTrue(
        total >= 4, "expected at least 4 multipart entries (2+ event/file pairs), got " + total);
    assertTrue(
        total % 2 == 0,
        "expected an even number of multipart entries (event/file pairs), got " + total);
    for (int i = 0; i < total; i += 2) {
      BatchUploader.MultiPartContent eventContent = symbolUploaderMock.multiPartContents.get(i);
      assertEquals("event", eventContent.getPartName());
      BatchUploader.MultiPartContent symbolContent =
          symbolUploaderMock.multiPartContents.get(i + 1);
      assertEquals(MediaType.get("application/gzip"), symbolContent.getMediaType());
    }
  }

  private static String assertMultipartContent(SymbolUploaderMock symbolUploaderMock, int index) {
    BatchUploader.MultiPartContent eventContent = symbolUploaderMock.multiPartContents.get(index);
    assertEquals("event", eventContent.getPartName());
    BatchUploader.MultiPartContent symbolContent =
        symbolUploaderMock.multiPartContents.get(index + 1);
    assertEquals("file", symbolContent.getPartName());
    return new String(symbolContent.getContent());
  }

  @Test
  public void flushDoesNotThrowWhenUploadFails() {
    SymbolUploaderMock symbolUploaderMock =
        new SymbolUploaderMock() {
          @Override
          public void uploadAsMultipart(String tags, MultiPartContent... parts) {
            throw new RuntimeException("upload failed");
          }
        };
    Config config = mock(Config.class);
    when(config.getServiceName()).thenReturn("service1");
    when(config.isSymbolDatabaseCompressed()).thenReturn(false);
    SymbolSink symbolSink = new SymbolSink(config, symbolUploaderMock, MAX_SYMDB_UPLOAD_SIZE);
    symbolSink.addScope(Scope.builder(ScopeType.JAR, null, 0, 0).build());
    assertDoesNotThrow(symbolSink::flush);
  }

  static class SymbolUploaderMock extends BatchUploader {
    final List<MultiPartContent> multiPartContents = new ArrayList<>();

    public SymbolUploaderMock() {
      super("mock", Config.get(), "http://localhost", SymbolSink.RETRY_POLICY);
    }

    @Override
    public void uploadAsMultipart(String tags, MultiPartContent... parts) {
      multiPartContents.addAll(Arrays.asList(parts));
    }
  }
}
