package datadog.trace.instrumentation.tomcat7

import datadog.trace.api.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import spock.lang.Specification

class ParameterCollectorImplTest extends Specification {

  void 'getContents returns empty list when no parts added'() {
    expect:
    new ParameterCollector.ParameterCollectorImpl(true).getContents().isEmpty()
  }

  void 'addPart skips content when filename is null'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new TestPart(null, 'some body'))

    then:
    collector.getContents().isEmpty()
    collector.getFilenames().isEmpty()
  }

  void 'addPart reads content but skips filename when filename is empty string'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new TestPart('', 'some body'))

    then:
    collector.getContents() == ['some body']
    collector.getFilenames().isEmpty()
  }

  void 'addPart reads content for file part with filename'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new TestPart('file.txt', 'hello world'))

    then:
    collector.getContents() == ['hello world']
    collector.getFilenames() == ['file.txt']
  }

  void 'addPart reads content for multiple files'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new TestPart('a.txt', 'content-a'))
    collector.addPart(new TestPart('b.txt', 'content-b'))

    then:
    collector.getContents() == ['content-a', 'content-b']
    collector.getFilenames() == ['a.txt', 'b.txt']
  }

  void 'addPart truncates content at MAX_CONTENT_BYTES'() {
    given:
    def maxBytes = Config.get().getAppSecConfig().maxFileContentBytes()
    def collector = new ParameterCollector.ParameterCollectorImpl(true)
    def longContent = 'X' * (maxBytes + 500)

    when:
    collector.addPart(new TestPart('big.bin', longContent))

    then:
    collector.getContents()[0].length() == maxBytes
  }

  void 'addPart reads exactly MAX_CONTENT_BYTES when content is exactly that size'() {
    given:
    def maxBytes = Config.get().getAppSecConfig().maxFileContentBytes()
    def collector = new ParameterCollector.ParameterCollectorImpl(true)
    def content = 'Y' * maxBytes

    when:
    collector.addPart(new TestPart('exact.bin', content))

    then:
    collector.getContents()[0].length() == maxBytes
  }

  void 'addPart stops collecting content after MAX_FILES_TO_INSPECT files but still collects filenames'() {
    given:
    def maxFiles = Config.get().getAppSecConfig().maxFileContentCount()
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    (1..maxFiles + 1).each { i -> collector.addPart(new TestPart("file${i}.txt", "content${i}")) }

    then:
    collector.getContents().size() == maxFiles
    collector.getFilenames().size() == maxFiles + 1
  }

  void 'addPart adds empty string when getInputStream throws'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new FailingPart('bad.txt'))

    then:
    collector.getContents() == ['']
    collector.getFilenames() == ['bad.txt']
  }

  void 'addPart preserves ISO-8859-1 bytes'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)
    def bytes = (0..255).collect { (byte) it } as byte[]
    def expected = new String(bytes, 'ISO-8859-1')

    when:
    collector.addPart(new RawBytesPart('binary.bin', bytes))

    then:
    collector.getContents()[0] == expected
  }

  void 'addPart skips content when inspectContent is false but still collects filename'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(false)

    when:
    collector.addPart(new TestPart('file.txt', 'hello world'))

    then:
    collector.getContents().isEmpty()
    collector.getFilenames() == ['file.txt']
  }

  void 'addPart falls back to getFilename() when getSubmittedFileName() is absent (Tomcat 7)'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)

    when:
    collector.addPart(new Tomcat7Part('tomcat7.txt', 'tomcat7 content'))

    then:
    collector.getContents() == ['tomcat7 content']
    collector.getFilenames() == ['tomcat7.txt']
  }

  void 'addPart uses Content-Type charset declared by part'() {
    given:
    def collector = new ParameterCollector.ParameterCollectorImpl(true)
    def text = 'héllo wörld'
    def bytes = text.getBytes('UTF-8')

    when:
    collector.addPart(new TestPartWithContentType('utf8.txt', bytes, 'text/plain; charset=UTF-8'))

    then:
    collector.getContents()[0] == text
  }

  void 'ParameterCollectorNoop getContents returns empty list'() {
    expect:
    ParameterCollector.ParameterCollectorNoop.INSTANCE.getContents().isEmpty()
  }

  void 'concurrent addPart with two different Part classes never drops parts due to stale cache'() {
    // Regression test for the TOCTOU race in the static method cache:
    // with 4 flat volatile fields, thread A could pass the "cache == classA" check,
    // then thread B could overwrite the fields with classB's methods, and thread A
    // would invoke classB.getFilename on a classA instance → IllegalArgumentException
    // → part silently dropped. The immutable CachedMethods holder fixes this because
    // each thread reads the volatile reference once into a local variable and uses
    // only that consistent snapshot.
    given:
    def iterations = 2000
    def latch = new CountDownLatch(1)
    def thread1Errors = new CopyOnWriteArrayList<String>()
    def thread2Errors = new CopyOnWriteArrayList<String>()

    // Each thread uses its own collector and its own Part class to maximise
    // cache-flip interleaving (the static cache alternates between the two classes).
    def thread1 = Thread.start {
      latch.await()
      (1..iterations).each { i ->
        def collector = new ParameterCollector.ParameterCollectorImpl(false)
        collector.addPart(new TestPart("tp-${i}.txt", 'x'))
        if (collector.getFilenames() != ["tp-${i}.txt"]) {
          thread1Errors.add("iter ${i}: got ${collector.getFilenames()}")
        }
      }
    }

    def thread2 = Thread.start {
      latch.await()
      (1..iterations).each { i ->
        def collector = new ParameterCollector.ParameterCollectorImpl(false)
        collector.addPart(new Tomcat7Part("t7-${i}.txt", 'x'))
        if (collector.getFilenames() != ["t7-${i}.txt"]) {
          thread2Errors.add("iter ${i}: got ${collector.getFilenames()}")
        }
      }
    }

    when:
    latch.countDown()
    thread1.join(30_000)
    thread2.join(30_000)

    then:
    thread1Errors.isEmpty()
    thread2Errors.isEmpty()
  }

  // --- helper classes ---

  static class TestPart {
    private final String filename
    private final String content

    TestPart(String filename, String content) {
      this.filename = filename
      this.content = content
    }

    String getSubmittedFileName() {
      filename
    }

    InputStream getInputStream() {
      new ByteArrayInputStream((content ?: '').getBytes('ISO-8859-1'))
    }

    String getContentType() {
      null
    }
  }

  static class FailingPart {
    private final String filename

    FailingPart(String filename) {
      this.filename = filename
    }

    String getSubmittedFileName() {
      filename
    }

    InputStream getInputStream() {
      throw new IOException('simulated error')
    }
  }

  static class RawBytesPart {
    private final String filename
    private final byte[] bytes

    RawBytesPart(String filename, byte[] bytes) {
      this.filename = filename
      this.bytes = bytes
    }

    String getSubmittedFileName() {
      filename
    }

    InputStream getInputStream() {
      new ByteArrayInputStream(bytes)
    }

    String getContentType() {
      'text/plain; charset=ISO-8859-1'
    }
  }

  /** Simulates a Tomcat 7 ApplicationPart that only exposes getFilename(), not getSubmittedFileName(). */
  static class Tomcat7Part {
    private final String filename
    private final String content

    Tomcat7Part(String filename, String content) {
      this.filename = filename
      this.content = content
    }

    String getFilename() {
      filename
    }

    InputStream getInputStream() {
      new ByteArrayInputStream((content ?: '').getBytes('ISO-8859-1'))
    }

    String getContentType() {
      null
    }
  }

  static class TestPartWithContentType {
    private final String filename
    private final byte[] bytes
    private final String contentType

    TestPartWithContentType(String filename, byte[] bytes, String contentType) {
      this.filename = filename
      this.bytes = bytes
      this.contentType = contentType
    }

    String getSubmittedFileName() {
      filename
    }

    InputStream getInputStream() {
      new ByteArrayInputStream(bytes)
    }

    String getContentType() {
      contentType
    }
  }
}
