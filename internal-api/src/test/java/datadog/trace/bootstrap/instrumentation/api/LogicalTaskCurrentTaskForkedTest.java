package datadog.trace.bootstrap.instrumentation.api;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.InternalContextKeys.SPAN_KEY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Which task {@link LogicalTasks#currentTask()} names when the active context names none. Forked:
 * {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
@ExtendWith(WithConfigExtension.class)
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class LogicalTaskCurrentTaskForkedTest {
  private static final long TTL = SECONDS.toNanos(60);

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, TTL);
  // created on the test thread: the thread that started the root span
  private final LogicalTraceState trace =
      new LogicalTraceState(sink, 42L, System.nanoTime() + TTL, 2000, 10L);
  private final List<Context> asked = new ArrayList<>();

  @BeforeEach
  void install() {
    LogicalTasks.install(engine);
  }

  @AfterEach
  void uninstall() {
    LogicalTasks.uninstall(engine);
  }

  @Test
  void keylessContextOffTheRootThreadRunsInTheTaskBelowIt() {
    LogicalTask writer = recordedChild(trace);
    engine.bindThreadHooks(new Hooks(writer, asked));
    Context stored = spanContext(trace);

    LogicalTask current = offTheRootThread(stored);

    assertSame(writer, current);
    assertEquals(1, asked.size());
    assertSame(stored, asked.get(0));
  }

  @Test
  void keylessContextOnTheRootThreadRunsInTheRootWithoutAskingTheThread() {
    engine.bindThreadHooks(new Hooks(recordedChild(trace), asked));

    LogicalTask current = attachedCurrentTask(spanContext(trace));

    assertSame(trace.rootTask(), current);
    assertEquals(0, asked.size());
  }

  @Test
  void keylessContextWithNoTaskBelowRunsInTheRoot() {
    engine.bindThreadHooks(new Hooks(null, asked));

    assertSame(trace.rootTask(), offTheRootThread(spanContext(trace)));
    assertEquals(1, asked.size());
  }

  @Test
  void keylessContextWithNoThreadHooksRunsInTheRoot() {
    assertSame(trace.rootTask(), offTheRootThread(spanContext(trace)));
  }

  @Test
  void contextNamingATaskOfItsTraceRunsInItWithoutAskingTheThread() {
    LogicalTask named = recordedChild(trace);
    engine.bindThreadHooks(new Hooks(recordedChild(trace), asked));

    LogicalTask current = offTheRootThread(spanContext(trace).with(LogicalTask.CONTEXT_KEY, named));

    assertSame(named, current);
    assertEquals(0, asked.size());
  }

  @Test
  void keyOfAnotherTraceIsAsNoKey() {
    LogicalTraceState other = new LogicalTraceState(sink, 43L, System.nanoTime() + TTL, 2000, 10L);
    LogicalTask foreign = recordedChild(other);
    LogicalTask writer = recordedChild(trace);
    engine.bindThreadHooks(new Hooks(writer, asked));

    LogicalTask current =
        offTheRootThread(spanContext(trace).with(LogicalTask.CONTEXT_KEY, foreign));

    assertSame(writer, current);
    assertEquals(1, asked.size());
  }

  @Test
  void contextOfNoSampledTraceHasNoTaskAndAsksNothing() {
    engine.bindThreadHooks(new Hooks(recordedChild(trace), asked));

    assertNull(offTheRootThread(spanContext(null)));
    assertNull(offTheRootThread(Context.root()));
    assertEquals(0, asked.size());
  }

  private static LogicalTask recordedChild(LogicalTraceState state) {
    LogicalTask child = LogicalTask.pendingChild(state.rootTask(), 20L);
    child.describe(LogicalTaskCurrentTaskForkedTest.class);
    return child;
  }

  private static LogicalTask offTheRootThread(Context context) {
    AtomicReference<LogicalTask> current = new AtomicReference<>();
    Thread thread = new Thread(() -> current.set(attachedCurrentTask(context)), "callback");
    thread.start();
    try {
      thread.join();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
    return current.get();
  }

  private static LogicalTask attachedCurrentTask(Context context) {
    try (ContextScope ignored = context.attach()) {
      return LogicalTasks.currentTask();
    }
  }

  private static Context spanContext(LogicalTraceState state) {
    AgentTraceCollector collector = mock(AgentTraceCollector.class);
    when(collector.getLogicalTraceState()).thenReturn(state);
    AgentSpanContext spanContext = mock(AgentSpanContext.class);
    when(spanContext.getTraceCollector()).thenReturn(collector);
    AgentSpan span = mock(AgentSpan.class);
    when(span.spanContext()).thenReturn(spanContext);
    return Context.root().with(SPAN_KEY, span);
  }

  private static final class Hooks implements LogicalTasks.ThreadHooks {
    private final LogicalTask below;
    private final List<Context> asked;

    Hooks(LogicalTask below, List<Context> asked) {
      this.below = below;
      this.asked = asked;
    }

    @Override
    public void onMount() {}

    @Override
    public void onUnmount() {}

    @Override
    public LogicalTask completingTask(LogicalTraceState trace) {
      return null;
    }

    @Override
    public LogicalTask beginWait() {
      return null;
    }

    @Override
    public void endWait(LogicalTask waiting) {}

    @Override
    public synchronized LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
      asked.add(context);
      return below;
    }
  }
}
