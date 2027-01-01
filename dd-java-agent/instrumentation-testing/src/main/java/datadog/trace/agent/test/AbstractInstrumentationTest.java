package datadog.trace.agent.test;

import static java.util.function.UnaryOperator.identity;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.classinject.ClassInjector;
import datadog.trace.agent.test.assertions.TraceAssertions;
import datadog.trace.agent.test.assertions.TraceMatcher;
import datadog.trace.agent.test.datastreams.MockFeaturesDiscovery;
import datadog.trace.agent.test.datastreams.RecordingDataStreamsWriter;
import datadog.trace.agent.test.scopediag.TrackScopeContinuations;
import datadog.trace.agent.tooling.AgentInstaller;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers;
import datadog.trace.api.Config;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.api.Pair;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.datastreams.DataStreamsTransactionExtractor;
import datadog.trace.api.sampling.SamplingRule.SpanSamplingRule;
import datadog.trace.api.sampling.SamplingRule.TraceSamplingRule;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.bootstrap.InstrumentationErrors;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.TracerAPI;
import datadog.trace.common.metrics.EventListener;
import datadog.trace.common.metrics.Sink;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.core.PendingTrace;
import datadog.trace.core.TraceCollector;
import datadog.trace.core.datastreams.DataStreamsMonitoring;
import datadog.trace.core.datastreams.DefaultDataStreamsMonitoring;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.context.AllowContextTestingExtension;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.opentest4j.AssertionFailedError;

/**
 * Base class for instrumentation tests using JUnit Jupiter.
 *
 * <p>The base class is limited to APM tracing capabilities on purpose. Any other product-related
 * testing must extends this class, or better, use composition-based JUnit extension mechanism.
 *
 * <ul>
 *   <li>{@code @BeforeAll}: Installs the agent and creates a shared tracer
 *   <li>{@code @BeforeEach}: Flushes and resets the writer
 *   <li>{@code @AfterEach}: Flushes the tracer
 *   <li>{@code @AfterAll}: Closes the tracer and removes the agent transformer
 * </ul>
 */
@WithConfig(key = "detailed.instrumentation.errors", value = "true")
@TrackScopeContinuations
@ExtendWith({
  TestClassShadowingExtension.class,
  AllowContextTestingExtension.class,
  LegacyContextTestingExtension.class
})
public abstract class AbstractInstrumentationTest {
  static final Instrumentation INSTRUMENTATION = ByteBuddyAgent.getInstrumentation();

  static final long TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(20);

  protected static final InstrumentationTestConfig testConfig = new InstrumentationTestConfig();
  // Mirrors InstrumentationSpecification.TEST_PROFILING_CONTEXT_INTEGRATION: the Groovy base class
  // already installs this recording integration for every instrumentation spec, so the JUnit base
  // class does the same to keep both harnesses behaviourally identical. Not a mock, because that
  // would break exhaustive interaction-verifying tests.
  protected static final TestProfilingContextIntegration testProfilingContextIntegration =
      new TestProfilingContextIntegration();

  protected static TracerAPI tracer;
  protected static ListWriter writer;

  protected static RecordingDataStreamsWriter dsmWriter;
  private static ClassFileTransformer activeTransformer;
  private static ClassFileTransformerListener transformerListener;

  @BeforeAll
  static void initAll() {
    InstrumentationErrors.resetErrors();

    // If this fails, it's likely the result of another test loading Config before it can be
    // injected into the bootstrap classpath.
    assertNull(Config.class.getClassLoader(), "Config must load on the bootstrap classpath.");

    // Create shared test writer and tracer
    writer = new ListWriter();
    DataStreamsMonitoring dataStreamsMonitoring = null;
    if (Config.get().isDataStreamsEnabled()) {
      dsmWriter = new RecordingDataStreamsWriter();
      TraceConfig traceConfig = new DataStreamsTraceConfig();
      Sink sink =
          new Sink() {
            @Override
            public void accept(int messageCount, List<ByteBuffer> chunks) {}

            @Override
            public void register(EventListener listener) {}
          };
      dataStreamsMonitoring =
          new DefaultDataStreamsMonitoring(
              sink,
              new MockFeaturesDiscovery(true),
              SystemTimeSource.INSTANCE,
              () -> traceConfig,
              dsmWriter,
              TimeUnit.MILLISECONDS.toNanos(250));
    }
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName(testConfig.idGenerationStrategy))
            .strictTraceWrites(true)
            .profilingContextIntegration(testProfilingContextIntegration)
            .dataStreamsMonitoring(dataStreamsMonitoring)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;

    ClassInjector.enableClassInjection(INSTRUMENTATION);

    // if a test enables the instrumentation it verifies,
    // the cache needs to be recomputed taking into account that instrumentation's matchers
    ClassLoaderMatchers.resetState();

    assertTrue(
        ServiceLoader.load(
                InstrumenterModule.class, AbstractInstrumentationTest.class.getClassLoader())
            .iterator()
            .hasNext(),
        "No instrumentation found");
    transformerListener = new ClassFileTransformerListener();
    activeTransformer =
        AgentInstaller.installBytebuddyAgent(
            INSTRUMENTATION, true, AgentInstaller.getEnabledSystems(), false, transformerListener);

    // check for instrumentation issues during installation
    assertTrue(InstrumentationErrors.noErrors(), InstrumentationErrors::describeErrors);
  }

  @BeforeEach
  public void init() {
    InstrumentationErrors.resetErrors(); // reset for each test
    tracer.flush();
    writer.start();
  }

  @AfterEach
  public void tearDown() {
    tracer.flush();

    // check for instrumentation issues while running each test
    assertTrue(InstrumentationErrors.noErrors(), InstrumentationErrors::describeErrors);
  }

  @AfterAll
  static void tearDownAll() {
    if (tracer != null) {
      tracer.close();
      tracer = null;
    }
    if (writer != null) {
      writer.close();
      writer = null;
    }
    dsmWriter = null;
    if (activeTransformer != null) {
      INSTRUMENTATION.removeTransformer(activeTransformer);
      activeTransformer = null;
    }
    // All cleanups should happen before this verify call.
    // If not, a failing assertion may prevent cleanup
    if (transformerListener != null) {
      transformerListener.verify();
      transformerListener = null;
    }
  }

  /**
   * Checks the structure of the traces captured from the test tracer.
   *
   * @param matchers The matchers to verify the trace collection, one matcher by expected trace.
   */
  protected void assertTraces(TraceMatcher... matchers) {
    assertTraces(identity(), matchers);
  }

  /**
   * Checks the structure of the traces captured from the test tracer.
   *
   * @param options The {@link TraceAssertions.Options} to configure the checks.
   * @param matchers The matchers to verify the trace collection, one matcher by expected trace.
   */
  protected void assertTraces(
      UnaryOperator<TraceAssertions.Options> options, TraceMatcher... matchers) {
    int expectedTraceCount = matchers.length;
    try {
      writer.waitForTraces(expectedTraceCount);
    } catch (InterruptedException | TimeoutException e) {
      throw new AssertionFailedError("Timeout while waiting for traces", e);
    }
    TraceAssertions.assertTraces(writer, options, matchers);
  }

  /**
   * Blocks the current thread until the traces written match the given predicate or the timeout
   * occurs.
   *
   * @param predicate the condition that must be satisfied by the list of traces
   */
  protected void blockUntilTracesMatch(Predicate<List<List<DDSpan>>> predicate) {
    long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
    while (!predicate.test(writer)) {
      if (System.currentTimeMillis() > deadline) {
        throw new RuntimeException(new TimeoutException("Timed out waiting for traces/spans."));
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  protected void blockUntilChildSpansFinished(int numberOfSpans) {
    blockUntilChildSpansFinished(tracer.activeSpan(), numberOfSpans);
  }

  static void blockUntilChildSpansFinished(AgentSpan span, int numberOfSpans) {
    if (span instanceof DDSpan) {
      TraceCollector traceCollector = ((DDSpan) span).spanContext().getTraceCollector();
      if (!(traceCollector instanceof PendingTrace)) {
        throw new IllegalStateException(
            "Expected PendingTrace trace collector, got " + traceCollector.getClass().getName());
      }

      PendingTrace pendingTrace = (PendingTrace) traceCollector;
      long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;

      while (pendingTrace.size() < numberOfSpans) {
        if (System.currentTimeMillis() > deadline) {
          throw new RuntimeException(
              new TimeoutException(
                  "Timed out waiting for child spans. Received: " + pendingTrace.size()));
        }
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  /** Configuration for {@link AbstractInstrumentationTest}. */
  protected static class InstrumentationTestConfig {
    private String idGenerationStrategy = "SEQUENTIAL";

    public InstrumentationTestConfig idGenerationStrategy(String strategy) {
      this.idGenerationStrategy = strategy;
      return this;
    }
  }

  private static final class DataStreamsTraceConfig implements TraceConfig {
    @Override
    public boolean isTraceEnabled() {
      return true;
    }

    @Override
    public boolean isRuntimeMetricsEnabled() {
      return true;
    }

    @Override
    public boolean isLogsInjectionEnabled() {
      return true;
    }

    @Override
    public boolean isDataStreamsEnabled() {
      return true;
    }

    @Override
    public Map<String, String> getServiceMapping() {
      return null;
    }

    @Override
    public Map<String, String> getRequestHeaderTags() {
      return null;
    }

    @Override
    public Map<String, String> getResponseHeaderTags() {
      return null;
    }

    @Override
    public Map<String, String> getBaggageMapping() {
      return null;
    }

    @Override
    public Double getTraceSampleRate() {
      return null;
    }

    @Override
    public Map<String, String> getTracingTags() {
      return null;
    }

    @Override
    public Pair<String, CharSequence> getPreferredServiceNameAndSource() {
      return null;
    }

    @Override
    public List<? extends SpanSamplingRule> getSpanSamplingRules() {
      return null;
    }

    @Override
    public List<? extends TraceSamplingRule> getTraceSamplingRules() {
      return null;
    }

    @Override
    public List<DataStreamsTransactionExtractor> getDataStreamsTransactionExtractors() {
      return null;
    }
  }
}
