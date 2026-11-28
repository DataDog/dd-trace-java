package datadog.trace.api.civisibility.coverage;

import java.util.Collection;
import javax.annotation.Nullable;

/**
 * Gives line probes to classes that loaded while one of the tracer's class transformers ran on the
 * loading thread. The JDK runs no transformer of an agent for a class that loads while a
 * transformer of the same agent runs on the thread, so such a class gets no probes when it loads.
 * The tracer's helper injection loads classes that way: the supertypes of its helpers that no class
 * loaded before. The line probe collector hears of each injection, queues those classes, and
 * retransforms them from the next method entry that looks up its probe array outside the fast path,
 * which normally runs outside every transformer. The first entry into a class that loaded since
 * takes that path on every thread.
 */
public final class ProbeCatchUp {

  /** Queues the classes that need probes, and gives them their probes. */
  public interface Classes {

    /**
     * Queues the supertypes of helper classes that the tracer just defined in a class loader.
     * Called inside a transformer, so it must load no class.
     */
    void helpersInjected(Collection<Class<?>> helpers);

    /**
     * Gives probes to the queued classes. Called at the method entry of instrumented code, with the
     * thread marked busy with work of the recorder; a class it cannot give probes to yet stays
     * queued.
     */
    void insertProbes();
  }

  @Nullable private static volatile Classes classes;

  /** Whether classes are queued. The recorder reads it at every lookup outside the fast path. */
  private static volatile boolean pending;

  private ProbeCatchUp() {}

  /** Starts queueing the classes that helper injections load. */
  public static void start(Classes queue) {
    classes = queue;
  }

  /**
   * Called by the helper injector with the helper classes it defined. With line probes off, this is
   * one null check.
   */
  public static void helpersInjected(Collection<Class<?>> helpers) {
    Classes queue = classes;
    if (queue != null) {
      queue.helpersInjected(helpers);
    }
  }

  /** Called with {@code true} once classes are queued, and with {@code false} once none is. */
  public static void setPending(boolean queued) {
    pending = queued;
  }

  /**
   * Gives probes to the queued classes, unless the thread is busy with work of the recorder. Called
   * by the thread at a method entry, once its arrays are registered.
   */
  static void runPending(ThreadProbes threadProbes) {
    if (pending && !threadProbes.isBusy()) {
      insertProbes(threadProbes);
    }
  }

  private static void insertProbes(ThreadProbes threadProbes) {
    Classes queue = classes;
    if (queue == null) {
      return;
    }
    // probed code that the retransform runs on this thread, such as a mocking library's advice in
    // JDK methods, gets arrays that nothing reads rather than starting this again
    boolean wasBusy = threadProbes.enter();
    try {
      queue.insertProbes();
    } catch (Throwable e) {
      // instrumented code must never see an exception from the recorder
    } finally {
      threadProbes.exit(wasBusy);
    }
  }
}
