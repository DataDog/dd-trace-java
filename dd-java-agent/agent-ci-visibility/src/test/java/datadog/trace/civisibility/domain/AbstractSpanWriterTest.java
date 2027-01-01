package datadog.trace.civisibility.domain;

import static java.util.Comparator.comparingLong;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;

/** Base class for tests that need a global tracer writing spans to a {@link ListWriter}. */
@ExtendWith(LegacyContextTestingExtension.class)
public abstract class AbstractSpanWriterTest extends DDJavaSpecification {
  private static final String SPAN_LINKS_TAG = "_dd.span_links";

  protected static ListWriter testWriter;
  protected static CoreTracer testTracer;

  @BeforeAll
  static void setupTracer() {
    testWriter = new ListWriter();
    testTracer =
        CoreTracer.builder()
            .writer(testWriter)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .build();
    TracerInstaller.forceInstallGlobalTracer(testTracer);
  }

  @AfterAll
  static void closeTracer() {
    if (testTracer != null) {
      testTracer.close();
    }
  }

  @BeforeEach
  void startWriter() {
    assertNull(
        AgentSpan.current(),
        () -> "Span is active before test has started: " + AgentSpan.current());
    testTracer.flush();
    testWriter.start();
  }

  @AfterEach
  void flushTracer() {
    testTracer.flush();
  }

  /**
   * Waits for exactly {@code expectedSize} traces and returns them sorted by local root span start
   * time.
   */
  protected static List<List<DDSpan>> assertTraces(int expectedSize)
      throws InterruptedException, TimeoutException {
    testWriter.waitForTraces(expectedSize);
    List<List<DDSpan>> traces = new ArrayList<>(testWriter);
    assertEquals(expectedSize, traces.size());
    traces.sort(comparingLong(trace -> trace.get(0).getLocalRootSpan().getStartTime()));
    return traces;
  }

  /**
   * Checks the span type and the defaults every span must satisfy: not errored, a non-empty service
   * name and no span links.
   */
  protected static void assertSpan(DDSpan span, String expectedSpanType) {
    assertEquals(expectedSpanType, span.getSpanType());
    assertFalse(span.isError());
    assertNotNull(span.getServiceName());
    assertFalse(span.getServiceName().isEmpty());
    assertNull(span.getTag(SPAN_LINKS_TAG));
  }

  /** Returns the tag value as a {@code String}, converting {@code CharSequence} values. */
  protected static String stringTag(DDSpan span, String tagName) {
    Object value = span.getTag(tagName);
    return value != null ? value.toString() : null;
  }
}
