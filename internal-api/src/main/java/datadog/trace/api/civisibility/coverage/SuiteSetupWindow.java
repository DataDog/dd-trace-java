package datadog.trace.api.civisibility.coverage;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/**
 * Coverage of a suite's setup, such as the {@code @BeforeAll} methods of a JUnit 5 class: what the
 * thread that starts the suite runs until the suite hands its context to its first child. Every
 * test in the suite, nested suites included, is credited with these lines, and so is the suite
 * setup part of Shared. What runs after that is not setup: a test's own preparation, such as
 * building its test instance, belongs to that test, the first test included, and the suite's
 * teardown belongs to no test.
 *
 * <p>A framework integration calls {@link #open} when a suite starts, {@link #handOver} on the same
 * thread when the suite hands its context to a child, and {@link #finish} when the suite finished.
 */
public final class SuiteSetupWindow extends CoverageWindow {

  private static final ThreadLocal<SuiteSetupWindow> OPEN = new ThreadLocal<>();

  /** The setup hits that the tests of each running suite are credited with, by suite. */
  private static final Map<Object, Hits> HITS = new ConcurrentHashMap<>();

  static volatile boolean enabled;

  private final Object suite;
  @Nullable private final Hits outerHits;

  private SuiteSetupWindow(Object suite, @Nullable Hits outerHits) {
    this.suite = suite;
    this.outerHits = outerHits;
  }

  /**
   * A suite starts on this thread.
   *
   * @param suite the framework's object for the suite, which later calls pass again
   * @param parent the suite that contains it, if any
   * @param hasSetup whether the suite runs setup that its tests depend on; the tests of a suite
   *     without it are still credited with the setup of the suites that contain it
   */
  public static void open(Object suite, @Nullable Object parent, boolean hasSetup) {
    if (!enabled) {
      return;
    }
    Hits outerHits = parent != null ? HITS.get(parent) : null;
    // a suite that starts inside another window, such as a test that runs a test engine, leaves
    // its lines to that window
    if (hasSetup && OPEN.get() == null && !ProbeRecorder.threadProbes().hasOpenWindow()) {
      OPEN.set(new SuiteSetupWindow(suite, outerHits));
    } else if (outerHits != null) {
      HITS.put(suite, outerHits);
    }
  }

  /**
   * The suite hands its context to a child on this thread: its setup, if still open, ends. The
   * child's own preparation is not setup.
   */
  public static void handOver(Object suite) {
    SuiteSetupWindow window = OPEN.get();
    if (window == null || window.suite != suite) {
      return;
    }
    OPEN.remove();
    window.end();
  }

  /** The suite finished: its setup ends if no child started, and its hits are dropped. */
  public static void finish(Object suite) {
    SuiteSetupWindow window = OPEN.get();
    if (window != null && window.suite == suite) {
      OPEN.remove();
      // no test ran after this setup
      ProbeRecorder.addSuiteSetupHits(window.close());
    }
    HITS.remove(suite);
  }

  /** The setup hits that a test in {@code suite} is credited with, or null if there are none. */
  @Nullable
  static Hits hitsOf(@Nullable Object suite) {
    return suite != null ? HITS.get(suite) : null;
  }

  /**
   * Closes the window and gives its hits to the suite setup part of Shared and to the tests of the
   * suite.
   */
  private void end() {
    List<ClassHits> hits = close();
    ProbeRecorder.addSuiteSetupHits(hits);
    Hits suiteHits = hits.isEmpty() ? outerHits : new Hits(hits, outerHits);
    if (suiteHits != null) {
      HITS.put(suite, suiteHits);
    }
  }

  /** What the setup of a suite hit, linked to what the setup of the suites around it hit. */
  public static final class Hits {
    public final List<ClassHits> hits;
    @Nullable public final Hits outer;

    Hits(List<ClassHits> hits, @Nullable Hits outer) {
      this.hits = hits;
      this.outer = outer;
    }
  }
}
