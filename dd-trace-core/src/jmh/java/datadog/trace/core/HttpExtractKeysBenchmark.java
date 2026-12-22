package datadog.trace.core;

import static datadog.context.Context.root;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import datadog.context.Context;
import datadog.context.propagation.CarrierVisitor;
import datadog.context.propagation.Propagator;
import datadog.context.propagation.Propagators;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Extraction through the default (composite) propagator from an HTTP-style map carrier, which uses
 * the default CarrierVisitor overloads: no key filtering. {@code control} only walks the carrier,
 * so it measures run-to-run drift between the two commits.
 */
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Threads(1)
@Fork(value = 5, jvmArgsAppend = "-DTEST_LOG_LEVEL=warn")
public class HttpExtractKeysBenchmark {
  static final CarrierVisitor<Map<String, String>> GETTER =
      new CarrierVisitor<Map<String, String>>() {
        @Override
        public void forEachKeyValue(
            Map<String, String> carrier, BiConsumer<String, String> visitor) {
          carrier.forEach(visitor);
        }
      };

  /**
   * {@code browser}: typical request headers, no trace headers; {@code traced}: plus Datadog+W3C.
   */
  @Param({"browser", "traced"})
  String headers;

  CoreTracer tracer;
  Propagator propagator;
  Map<String, String> carrier;

  @Setup
  public void setup(Blackhole blackhole) {
    tracer = CoreTracer.builder().writer(new DropWriter(blackhole)).build();
    propagator = Propagators.defaultPropagator();
    if (!propagator.getClass().getSimpleName().contains("Composite")) {
      throw new IllegalStateException("not a composite: " + propagator.getClass());
    }
    carrier = new LinkedHashMap<>();
    carrier.put("host", "example.com");
    carrier.put("user-agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)");
    carrier.put("accept", "text/html,application/xhtml+xml");
    carrier.put("accept-encoding", "gzip, deflate, br");
    carrier.put("accept-language", "en-GB,en;q=0.9");
    carrier.put("connection", "keep-alive");
    carrier.put("cookie", "session=abc123");
    carrier.put("content-type", "application/json");
    if (headers.equals("traced")) {
      carrier.put("x-datadog-trace-id", "11803532876627986230");
      carrier.put("x-datadog-parent-id", "67667974448284343");
      carrier.put("x-datadog-sampling-priority", "1");
      carrier.put("x-datadog-tags", "_dd.p.dm=-0,_dd.p.tid=66a0f6c800000000");
      carrier.put("traceparent", "00-66a0f6c800000000a3ce929d0e0e4736-00f067aa0ba902b7-01");
      carrier.put("tracestate", "dd=s:1;p:00f067aa0ba902b7;t.dm:-0");
      Context extracted = propagator.extract(root(), carrier, GETTER);
      if (AgentSpan.fromContext(extracted) == null) {
        throw new IllegalStateException("nothing extracted");
      }
    }
  }

  @TearDown
  public void tearDown() {
    tracer.close();
  }

  @Benchmark
  public Context extract() {
    return propagator.extract(root(), carrier, GETTER);
  }

  @Benchmark
  public void control(Blackhole blackhole) {
    GETTER.forEachKeyValue(carrier, (k, v) -> blackhole.consume(v));
  }
}
