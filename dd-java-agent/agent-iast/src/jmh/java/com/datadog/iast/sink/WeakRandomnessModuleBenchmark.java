package com.datadog.iast.sink;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import com.datadog.iast.Dependencies;
import com.datadog.iast.IastRequestContext;
import com.datadog.iast.Reporter;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.overhead.Operation;
import com.datadog.iast.overhead.OverheadController;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.iast.IastContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import datadog.trace.common.writer.Writer;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.util.stacktrace.StackWalkerFactory;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * Cost of the weak-randomness hook that runs before every call to a {@code Random} or {@code
 * ThreadLocalRandom} method, in its steady state, where nothing is reported.
 *
 * <ul>
 *   <li>{@code stubbed*}: no tracer and a quota that is always used up, so only the hook's own work
 *       is measured.
 *   <li>{@code sampledRequest}: a real tracer, overhead controller and reporter, inside the active
 *       span of a request that IAST sampled and that has already reported the finding.
 *   <li>{@code unsampledRequest}: the same, inside a request that IAST didn't sample.
 * </ul>
 *
 * <p>Run it with one thread and with several: in a service, every request thread calls the hook.
 */
@Warmup(iterations = 3, time = 1000, timeUnit = MILLISECONDS)
@Measurement(iterations = 5, time = 1000, timeUnit = MILLISECONDS)
@Fork(5)
@OutputTimeUnit(NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class WeakRandomnessModuleBenchmark {
  /**
   * The call site passes the receiver's class; for ThreadLocalRandom it is always the same.
   */
  @Benchmark
  public void stubbedWeakRandom(final Stubbed state) {
    state.module.onWeakRandom(ThreadLocalRandom.class);
  }

  /**
   * A secure implementation is skipped before any reporting.
   */
  @Benchmark
  public void stubbedSecureRandom(final Stubbed state) {
    state.module.onWeakRandom(SecureRandom.class);
  }

  @Benchmark
  public void sampledRequest(final Real real, final SampledRequest request) {
    real.module.onWeakRandom(ThreadLocalRandom.class);
  }

  @Benchmark
  public void unsampledRequest(final Real real, final UnsampledRequest request) {
    real.module.onWeakRandom(ThreadLocalRandom.class);
  }

  @State(Scope.Benchmark)
  public static class Stubbed {
    WeakRandomnessModuleImpl module;

    @Setup(Level.Trial)
    public void setup() {
      module = new WeakRandomnessModuleImpl(
          new Dependencies(
              Config.get(),
              new Reporter(Config.get(), null),
              new QuotaExhausted(),
              StackWalkerFactory.INSTANCE,
              new NoContext()
          )
      );
    }
  }

  @State(Scope.Benchmark)
  public static class Real {
    WeakRandomnessModuleImpl module;

    @Setup(Level.Trial)
    public void setup() {
      AgentTracer.forceRegister(CoreTracer.builder().writer(new NoOpWriter()).build());
      module = new WeakRandomnessModuleImpl(
          new Dependencies(
              Config.get(),
              new Reporter(Config.get(), null),
              OverheadController.build(Config.get(), null),
              StackWalkerFactory.INSTANCE,
              new NoContext()
          )
      );
    }
  }

  /**
   * The active span of a request; each benchmark thread serves its own request.
   */
  @State(Scope.Thread)
  public static class SampledRequest {
    Request request;

    @Setup(Level.Trial)
    public void setup(final Real real) {
      request = new Request(real, new IastRequestContext());
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      request.close();
    }
  }

  @State(Scope.Thread)
  public static class UnsampledRequest {
    Request request;

    @Setup(Level.Trial)
    public void setup(final Real real) {
      request = new Request(real, null);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      request.close();
    }
  }

  private static final class Request {
    private final AgentSpan span;
    private final ContextScope scope;

    Request(final Real real, @Nullable final IastRequestContext iastContext) {
      final TagContext tagContext = new TagContext();
      if (iastContext != null) {
        tagContext.withRequestContextDataIast(iastContext);
      }
      span = AgentTracer.startSpan("iast", "benchmark", tagContext);
      scope = AgentTracer.activateSpan(span);
      // Reach the steady state before measuring: the finding is reported and the quota is spent.
      for (int i = 0; i < 100; i++) {
        real.module.onWeakRandom(ThreadLocalRandom.class);
      }
    }

    void close() {
      scope.close();
      span.finish();
    }
  }

  private static final class QuotaExhausted implements OverheadController {
    @Override
    public boolean acquireRequest() {
      return false;
    }

    @Override
    public void reset() {}

    @Override
    public int releaseRequest() {
      return 0;
    }

    @Override
    public boolean hasQuota(Operation operation, @Nullable AgentSpan span) {
      return false;
    }

    @Override
    public boolean consumeQuota(Operation operation, @Nullable AgentSpan span) {
      return false;
    }

    @Override
    public boolean consumeQuota(
        Operation operation,
        @Nullable AgentSpan span,
        @Nullable VulnerabilityType type
    ) {
      return false;
    }
  }

  private static final class NoContext extends IastContext.Provider {
    @Nullable
    @Override
    public IastContext resolve() {
      return null;
    }

    @Override
    public IastContext buildRequestContext() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void releaseRequestContext(@Nonnull IastContext context) {}
  }

  private static final class NoOpWriter implements Writer {
    @Override
    public void write(final List<DDSpan> trace) {}

    @Override
    public void start() {}

    @Override
    public boolean flush() {
      return false;
    }

    @Override
    public void close() {}

    @Override
    public void incrementDropCounts(final int spanCount) {}
  }
}
