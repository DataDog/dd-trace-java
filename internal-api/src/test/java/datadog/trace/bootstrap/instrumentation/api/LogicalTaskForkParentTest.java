package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which task a FORK comes from when the forking context names no task. */
class LogicalTaskForkParentTest {
  private static final long TTL = SECONDS.toNanos(60);

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();
  private final LogicalTasks engine = new LogicalTasks(sink, 1.0, 2000, TTL);
  private final LogicalTraceState trace =
      new LogicalTraceState(sink, 42L, System.nanoTime() + TTL, 2000, 10L);
  private final List<Context> asked = new ArrayList<>();

  private LogicalTask recordedChild(LogicalTask parent) {
    LogicalTask child = LogicalTask.pendingChild(parent, 20L);
    child.describe(LogicalTaskForkParentTest.class);
    return child;
  }

  private void bindReattaching(LogicalTask below) {
    engine.bindThreadHooks(new Hooks(below, asked));
  }

  @Test
  void keylessContextForksFromTheTaskTheThreadRunsBelowIt() {
    LogicalTask writer = recordedChild(trace.rootTask());
    bindReattaching(writer);
    Context reattached = Context.root();

    LogicalTask child = engine.fork(reattached, trace);

    assertNotNull(child);
    assertSame(writer, child.parent);
    assertEquals(1, asked.size());
    assertSame(reattached, asked.get(0));
  }

  @Test
  void inlineTaskBelowForksFromTheTaskItRunsUnder() {
    LogicalTask writer = recordedChild(trace.rootTask());
    bindReattaching(LogicalTask.inlineUnder(writer));

    assertSame(writer, engine.fork(Context.root(), trace).parent);
  }

  @Test
  void keylessContextWithNoTaskBelowForksFromTheRoot() {
    bindReattaching(null);

    assertSame(trace.rootTask(), engine.fork(Context.root(), trace).parent);
    assertEquals(1, asked.size());
  }

  @Test
  void keylessContextWithNoThreadHooksForksFromTheRoot() {
    assertSame(trace.rootTask(), engine.fork(Context.root(), trace).parent);
  }

  @Test
  void contextNamingATaskForksFromItWithoutAskingTheThread() {
    LogicalTask writer = recordedChild(trace.rootTask());
    LogicalTask other = recordedChild(trace.rootTask());
    bindReattaching(other);

    LogicalTask child = engine.fork(Context.root().with(LogicalTask.CONTEXT_KEY, writer), trace);

    assertSame(writer, child.parent);
    assertEquals(0, asked.size(), "the thread's activations are not consulted");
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
    public LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
      asked.add(context);
      return below;
    }
  }
}
