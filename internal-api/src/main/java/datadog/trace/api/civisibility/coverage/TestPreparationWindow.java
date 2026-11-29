package datadog.trace.api.civisibility.coverage;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/**
 * Coverage of the code that a test framework runs for a test before it reports the test started,
 * such as JUnit 5 building the test instance. A framework integration opens the window where it
 * starts preparing a test, on the thread that then runs the test, and the test's window takes it
 * over when the test starts. Probes that no test takes, as when the test is skipped before it
 * starts, go to Shared.
 *
 * <p>The preparation also takes what the framework ran while it constructed its object for the
 * test, such as JUnit 5 computing the display name of a test template invocation from the
 * invocation's arguments. That can happen on another thread, before the test is prepared (see
 * {@link #openConstruction}).
 *
 * <p>The window also carries the setup hits of the suites the test runs in (see {@link
 * SuiteSetupWindow}), so that a test skipped before it starts is not credited with them either.
 */
public final class TestPreparationWindow extends CoverageWindow {

  private static final ThreadLocal<TestPreparationWindow> OPEN = new ThreadLocal<>();

  /** The window open on a thread while a framework constructs its object for a test. */
  private static final ThreadLocal<TestPreparationWindow> OPEN_CONSTRUCTION = new ThreadLocal<>();

  /**
   * What the construction of each test's object hit, by that object, until the test is prepared.
   * Objects are told apart by identity: JUnit's descriptors are equal when their unique ids are,
   * and the tracer copies a descriptor, unique id included, before the test first runs.
   */
  private static final Map<Identity, List<ClassHits>> CONSTRUCTION_HITS = new ConcurrentHashMap<>();

  private static volatile boolean enabled;

  @Nullable private final SuiteSetupWindow.Hits suiteSetupHits;

  private TestPreparationWindow(@Nullable SuiteSetupWindow.Hits suiteSetupHits) {
    this.suiteSetupHits = suiteSetupHits;
  }

  /**
   * Called once line probes are inserted; until then {@link #open}, {@link #openConstruction} and
   * {@link SuiteSetupWindow#open} do nothing.
   */
  public static void enable() {
    enabled = true;
    SuiteSetupWindow.enable();
  }

  /**
   * Opens a window on this thread, first giving any window still open on it to Shared. The window
   * takes what the construction of the test's object hit.
   *
   * @param test the framework's object for the test, as passed to {@link #closeConstruction}, or
   *     null
   * @param suite the framework's object for the suite the test runs in, as passed to {@link
   *     SuiteSetupWindow#open}, or null
   */
  public static void open(@Nullable Object test, @Nullable Object suite) {
    if (!enabled) {
      return;
    }
    discard();
    TestPreparationWindow window = new TestPreparationWindow(SuiteSetupWindow.hitsOf(suite));
    if (test != null && !CONSTRUCTION_HITS.isEmpty()) {
      List<ClassHits> constructionHits = CONSTRUCTION_HITS.remove(new Identity(test));
      if (constructionHits != null) {
        window.addHits(constructionHits);
      }
    }
    OPEN.set(window);
  }

  /**
   * Removes the window open on this thread, if any, so that the window of the test that starts can
   * take it over.
   */
  @Nullable
  public static TestPreparationWindow detach() {
    TestPreparationWindow window = OPEN.get();
    if (window != null) {
      OPEN.remove();
    }
    return window;
  }

  /** Gives the probes of the window open on this thread, if any, to Shared. */
  public static void discard() {
    CoverageWindow window = detach();
    if (window != null) {
      ProbeRecorder.addSharedHits(window.close());
    }
  }

  /**
   * Opens a window on this thread while a framework constructs its object for a test, first giving
   * any such window still open on it to Shared. A test that runs a test engine keeps what the
   * engine runs to construct its own tests' objects, so no window opens inside a test's window.
   *
   * @return the window, to pass to {@link #closeConstruction}, or null if line probes are not
   *     inserted or a test's window is open on this thread
   */
  @Nullable
  public static CoverageWindow openConstruction() {
    if (!enabled) {
      return null;
    }
    discardOpenConstruction();
    CoverageWindow innermost = ProbeRecorder.threadProbes().innermostWindow();
    if (innermost != null
        && !(innermost instanceof TestPreparationWindow)
        && !SuiteSetupWindow.isSuiteWindow(innermost)) {
      return null;
    }
    TestPreparationWindow window = new TestPreparationWindow(null);
    OPEN_CONSTRUCTION.set(window);
    return window;
  }

  /**
   * Closes a window that {@link #openConstruction} returned on this thread, keeping what it hit for
   * the test's preparation.
   *
   * @param test the framework's object for the test, as later passed to {@link #open}
   */
  public static void closeConstruction(@Nullable CoverageWindow window, Object test) {
    if (window == null || OPEN_CONSTRUCTION.get() != window) {
      // given to Shared already
      return;
    }
    OPEN_CONSTRUCTION.remove();
    List<ClassHits> hits = window.close();
    if (!hits.isEmpty()) {
      CONSTRUCTION_HITS.put(new Identity(test), hits);
    }
  }

  /**
   * Gives the probes of a construction window still open on this thread, as when the constructor
   * threw, to Shared.
   */
  public static void discardOpenConstruction() {
    TestPreparationWindow window = OPEN_CONSTRUCTION.get();
    if (window != null) {
      OPEN_CONSTRUCTION.remove();
      ProbeRecorder.addSharedHits(window.close());
    }
  }

  /**
   * Gives to Shared what the construction of a test's object hit, for an object that is never
   * prepared.
   */
  public static void discardConstructionHits(Object test) {
    if (CONSTRUCTION_HITS.isEmpty()) {
      return;
    }
    List<ClassHits> hits = CONSTRUCTION_HITS.remove(new Identity(test));
    if (hits != null) {
      ProbeRecorder.addSharedHits(hits);
    }
  }

  /** Gives to Shared what the construction of tests that were never prepared hit. */
  public static void discardConstructionHits() {
    for (Identity test : CONSTRUCTION_HITS.keySet()) {
      List<ClassHits> hits = CONSTRUCTION_HITS.remove(test);
      if (hits != null) {
        ProbeRecorder.addSharedHits(hits);
      }
    }
  }

  /** The setup hits of the suites the test runs in, or null if there are none. */
  @Nullable
  public SuiteSetupWindow.Hits suiteSetupHits() {
    return suiteSetupHits;
  }

  /** A key that compares objects by identity. */
  private static final class Identity {
    private final Object object;

    Identity(Object object) {
      this.object = object;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(object);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Identity && ((Identity) other).object == object;
    }
  }
}
