package datadog.trace.core;

import static java.util.concurrent.TimeUnit.MICROSECONDS;

import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.core.scopemanager.LegacyContextManager;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Benchmark)
@Warmup(iterations = 3)
@Measurement(iterations = 5)
@BenchmarkMode(Mode.Throughput)
@Threads(8)
@OutputTimeUnit(MICROSECONDS)
@Fork(value = 1)
public class ScopeLifecycleBenchmark {
  static final CoreTracer TRACER = CoreTracer.builder().build();

  static {
    LegacyContextManager.install();
    LegacyContextManager.bind(TRACER.getHealthMetrics(), TRACER.getProfilingContext());
    AgentTracer.forceRegister(TRACER);
  }

  @State(Scope.Thread)
  public static class ThreadState {
    AgentSpan span;
    AgentSpan childSpan;
    ContextScope activeScope;

    @Setup(Level.Iteration)
    public void setup() {
      span = TRACER.startSpan("benchmark", "parent");
      childSpan = TRACER.startSpan("benchmark", "child");
      activeScope = span.attachWithContext();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
      activeScope.close();
      childSpan.finish();
      span.finish();
    }
  }

  @Benchmark
  public void activateAndClose(ThreadState state) {
    ContextScope scope = state.span.attachWithContext();
    scope.close();
  }

  @Benchmark
  public void activateSameSpan(ThreadState state) {
    ContextScope outer = state.span.attachWithContext();
    ContextScope inner = state.span.attachWithContext();
    inner.close();
    outer.close();
  }

  /** Attaches a child span under a different, already active parent: the common case. */
  @Benchmark
  public void activateChildAndClose(ThreadState state) {
    ContextScope scope = state.childSpan.attachWithContext();
    scope.close();
  }

  @Benchmark
  public void nestedActivateAndClose(ThreadState state) {
    ContextScope parentScope = state.span.attachWithContext();
    ContextScope childScope = state.childSpan.attachWithContext();
    childScope.close();
    parentScope.close();
  }

  @Benchmark
  public AgentSpan activeSpanLookup(ThreadState state) {
    return AgentSpan.current();
  }
}
