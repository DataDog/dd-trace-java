package com.datadog.debugger.symbol;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static utils.TestClassFileHelper.getClassFileBytes;
import com.datadog.debugger.sink.SymbolSink;
import com.datadog.debugger.util.ClassNameFiltering;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.mockito.ArgumentCaptor;

class SymbolAggregatorTest {
  @Test
  void testScanQueuedJars() {
    SymbolSink symbolSink = mock(SymbolSink.class);
    SymbolAggregator symbolAggregator =
        spy(new SymbolAggregator(ClassNameFiltering.allowAll(), emptyList(), symbolSink, 1));
    URL jarFileUrl = getClass().getResource("/debugger-symbol.jar");
    CodeSource codeSource = new CodeSource(jarFileUrl, (java.security.cert.Certificate[]) null);
    ProtectionDomain protectionDomain = new ProtectionDomain(codeSource, null);
    symbolAggregator.parseClass(null, null, protectionDomain);
    symbolAggregator.scanQueuedJars(null);
    ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
    verify(symbolAggregator, atLeastOnce())
      .parseClass(any(), captor.capture(), any(), eq(jarFileUrl.getFile()));
    // captor.getAllValues().get(0) is the first argument of the first invocation of parseClass with
    // null
    assertEquals(
        "com/datadog/debugger/symbol/SymbolExtraction01.class",
        captor.getAllValues().get(1)
    );
    assertEquals(
        "BOOT-INF/classes/org/springframework/samples/petclinic/vet/VetController.class",
        captor.getAllValues().get(2)
    );
  }

  @Test
  void testScanQueuedCorruptedJars() {
    SymbolSink symbolSink = mock(SymbolSink.class);
    SymbolAggregator symbolAggregator =
        spy(new SymbolAggregator(ClassNameFiltering.allowAll(), emptyList(), symbolSink, 1));
    // add first a corrupted jar
    URL corruptedUrl = getClass().getResource("/com/datadog/debugger/classfiles/CommandLine.class");
    CodeSource corruptedCodeSource =
        new CodeSource(corruptedUrl, (java.security.cert.Certificate[]) null);
    ProtectionDomain corruptedProtectionDomain = new ProtectionDomain(corruptedCodeSource, null);
    symbolAggregator.parseClass(null, null, corruptedProtectionDomain);
    // add second a clean jar
    URL jarFileUrl = getClass().getResource("/debugger-symbol.jar");
    CodeSource codeSource = new CodeSource(jarFileUrl, (java.security.cert.Certificate[]) null);
    ProtectionDomain protectionDomain = new ProtectionDomain(codeSource, null);
    symbolAggregator.parseClass(null, null, protectionDomain);
    symbolAggregator.scanQueuedJars(null);
    // clean jar should have been processed
    ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
    verify(symbolAggregator, atLeastOnce())
      .parseClass(any(), captor.capture(), any(), eq(jarFileUrl.getFile()));
    // captor.getAllValues().get(0) is the first argument of the first invocation of parseClass with
    // null
    assertEquals(
        "com/datadog/debugger/symbol/SymbolExtraction01.class",
        captor.getAllValues().get(1)
    );
    assertEquals(
        "BOOT-INF/classes/org/springframework/samples/petclinic/vet/VetController.class",
        captor.getAllValues().get(2)
    );
  }

  @Test
  void testScanJarClosesEntryStreams() throws Exception {
    SymbolSink symbolSink = mock(SymbolSink.class);
    CountingJarFile[] holder = new CountingJarFile[1];
    SymbolAggregator symbolAggregator =
        new SymbolAggregator(ClassNameFiltering.allowAll(), emptyList(), symbolSink, 1) {
      @Override
      JarFile openJarFile(File file) throws IOException {
        return holder[0] = new CountingJarFile(file);
      }
    };
    Path jarPath = Paths.get(getClass().getResource("/debugger-symbol.jar").toURI());
    symbolAggregator.scanJar(
        SymDBReport.NO_OP,
        jarPath,
        new ByteArrayOutputStream(8192),
        new byte[4096]
    );
    assertTrue(holder[0].opened.get() > 0);
    assertEquals(holder[0].opened.get(), holder[0].closed.get());
  }

  private static class CountingJarFile extends JarFile {
    final AtomicInteger opened = new AtomicInteger();
    final AtomicInteger closed = new AtomicInteger();

    CountingJarFile(File file) throws IOException {
      super(file);
    }

    @Override
    public synchronized InputStream getInputStream(ZipEntry ze) throws IOException {
      opened.incrementAndGet();
      return new FilterInputStream(super.getInputStream(ze)) {
        @Override
        public void close() throws IOException {
          closed.incrementAndGet();
          super.close();
        }
      };
    }
  }

  @Test
  @DisabledIf(
      value = "datadog.environment.JavaVirtualMachine#isJ9",
      disabledReason = "Flaky on J9 JVMs"
  )
  void testScopeFilter() {
    ScopeFilter mockFilter = mock(ScopeFilter.class);
    when(mockFilter.filterOut(any())).thenReturn(true);
    SymbolSink symbolSink = mock(SymbolSink.class);
    SymbolAggregator symbolAggregator =
        new SymbolAggregator(ClassNameFiltering.allowAll(), asList(mockFilter), symbolSink, 1);
    symbolAggregator.parseClass(
        SymDBReport.NO_OP,
        String.class.getTypeName(),
        getClassFileBytes(String.class),
        null
    );
    verify(mockFilter).filterOut(any());
    // filtered out class is not sent to the sink
    verify(symbolSink, never()).addScope(any());
    verify(symbolSink).addFilteredClass();
  }

  @Test
  void filteredClassesDoNotCountTowardFlushThreshold() {
    ScopeFilter stringFilter = scope -> String.class.getTypeName().equals(scope.getName());
    SymbolSink symbolSink = mock(SymbolSink.class);
    SymbolAggregator symbolAggregator =
        new SymbolAggregator(ClassNameFiltering.allowAll(), asList(stringFilter), symbolSink, 2);
    symbolAggregator.parseClass(
        SymDBReport.NO_OP,
        String.class.getTypeName(),
        getClassFileBytes(String.class),
        "jar1"
    );
    symbolAggregator.parseClass(
        SymDBReport.NO_OP,
        Integer.class.getTypeName(),
        getClassFileBytes(Integer.class),
        "jar1"
    );
    // only 1 class counted, threshold of 2 not reached
    verify(symbolSink, never()).addScope(any());
    verify(symbolSink).addFilteredClass();
    symbolAggregator.parseClass(
        SymDBReport.NO_OP,
        Long.class.getTypeName(),
        getClassFileBytes(Long.class),
        "jar1"
    );
    ArgumentCaptor<Scope> captor = ArgumentCaptor.forClass(Scope.class);
    verify(symbolSink).addScope(captor.capture());
    Scope jarScope = captor.getValue();
    assertEquals("jar1", jarScope.getName());
    assertEquals(
        asList(Integer.class.getTypeName(), Long.class.getTypeName()),
        jarScope.getScopes().stream().map(Scope::getName).collect(toList())
    );
  }
}
