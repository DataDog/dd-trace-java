package datadog.trace.api.civisibility.coverage;

import datadog.environment.SystemProperties;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

/**
 * Coverage of a suite's setup, such as the {@code @BeforeAll} methods of a JUnit 5 class: what the
 * thread that starts the suite runs until the suite hands its context to its first child. Every
 * test in the suite, nested suites included, is credited with these lines, and so is the suite
 * setup part of Shared. What runs after that is not setup: a test's own preparation, such as
 * building its test instance, belongs to that test, the first test included, and the suite's
 * teardown belongs to no test.
 *
 * <p>A suite that yields its tests while it runs, such as a JUnit 5 test template that computes the
 * arguments of each invocation from a data source, also credits that whole enumeration to its
 * tests, unless {@link #ENUMERATION_PROPERTY} turns that off. What the suite's thread runs from one
 * hand-over to the next is then setup too: it goes to the suite setup part of Shared, and each test
 * of the suite is credited with all of the enumeration. The report of a test that ends before the
 * enumeration does waits for it (see {@link #hold}).
 *
 * <p>A framework integration calls {@link #open} when a suite starts, {@link #handOver} on the same
 * thread when the suite hands its context to a child, {@link #endEnumeration} once the suite
 * yielded its last child, and {@link #finish} when the suite finished.
 */
public final class SuiteSetupWindow extends CoverageWindow {

  /**
   * Whether the tests of a suite that yields them while it runs are credited with all of that
   * enumeration, rather than with what the suite ran before its first test only. On unless set to
   * {@code false} or {@code 0}.
   */
  public static final String ENUMERATION_PROPERTY =
      "dd.civisibility.experiment.coverage.theory.rows";

  private static final ThreadLocal<SuiteSetupWindow> OPEN = new ThreadLocal<>();

  /** The enumeration a suite runs on this thread after its first hand-over. */
  private static final ThreadLocal<EnumerationWindow> OPEN_ENUMERATION = new ThreadLocal<>();

  /** The setup hits that the tests of each running suite are credited with, by suite. */
  private static final Map<Object, Hits> HITS = new ConcurrentHashMap<>();

  /** The enumerations that did not end yet, so that none keeps a report held for good. */
  private static final Set<Enumeration> RUNNING = ConcurrentHashMap.newKeySet();

  static volatile boolean enabled;

  private static volatile boolean creditingEnumeration;

  private final Object suite;
  @Nullable private final Hits outerHits;
  private final boolean creditsEnumeration;

  private SuiteSetupWindow(Object suite, @Nullable Hits outerHits, boolean creditsEnumeration) {
    this.suite = suite;
    this.outerHits = outerHits;
    this.creditsEnumeration = creditsEnumeration;
  }

  /** Called by {@link TestPreparationWindow#enable}. */
  static void enable() {
    String crediting = SystemProperties.get(ENUMERATION_PROPERTY);
    creditingEnumeration = !"false".equalsIgnoreCase(crediting) && !"0".equals(crediting);
    enabled = true;
  }

  /**
   * A suite starts on this thread.
   *
   * @param suite the framework's object for the suite, which later calls pass again
   * @param parent the suite that contains it, if any
   * @param hasSetup whether the suite runs setup that its tests depend on; the tests of a suite
   *     without it are still credited with the setup of the suites that contain it
   * @param yieldsTests whether the suite yields its tests while it runs, as a test template does
   */
  public static void open(
      Object suite, @Nullable Object parent, boolean hasSetup, boolean yieldsTests) {
    if (!enabled) {
      return;
    }
    // a thread that waits for the tests of a suite it enumerated can run other suites meanwhile
    endEnumeration();
    Hits outerHits = parent != null ? HITS.get(parent) : null;
    // a suite that starts inside another window, such as a test that runs a test engine, leaves
    // its lines to that window
    if (hasSetup && OPEN.get() == null && !ProbeRecorder.threadProbes().hasOpenWindow()) {
      OPEN.set(new SuiteSetupWindow(suite, outerHits, yieldsTests && creditingEnumeration));
    } else if (outerHits != null) {
      HITS.put(suite, outerHits);
    }
  }

  /**
   * The suite hands its context to a child on this thread: its setup, if still open, ends. The
   * child's own preparation is not setup. A suite that credits its enumeration to its tests adds
   * what it ran since the previous hand-over to that enumeration.
   */
  public static void handOver(Object suite) {
    SuiteSetupWindow window = OPEN.get();
    if (window != null && window.suite == suite) {
      OPEN.remove();
      Enumeration enumeration = window.end();
      if (enumeration != null) {
        OPEN_ENUMERATION.set(new EnumerationWindow(suite, enumeration));
      }
      return;
    }
    EnumerationWindow enumerationWindow = OPEN_ENUMERATION.get();
    if (enumerationWindow != null && enumerationWindow.suite == suite) {
      OPEN_ENUMERATION.remove();
      if (enumerationWindow.isInnermost()) {
        enumerationWindow.end();
        OPEN_ENUMERATION.set(new EnumerationWindow(suite, enumerationWindow.enumeration));
      } else {
        // a window opened after the enumeration's is still open, so the enumeration ends here
        enumerationWindow.endEnumeration();
      }
    }
  }

  /**
   * The suite whose enumeration runs on this thread, if any, yielded its last child: what the
   * thread runs from now on, such as tests of other suites while it waits for its own, is not
   * enumeration. Does nothing while a window opened after the enumeration's is open.
   */
  public static void endEnumeration() {
    if (!creditingEnumeration) {
      return;
    }
    EnumerationWindow window = OPEN_ENUMERATION.get();
    if (window != null && window.isInnermost()) {
      OPEN_ENUMERATION.remove();
      window.endEnumeration();
    }
  }

  /**
   * The suite finished: its setup ends if no child started, its enumeration ends if it still runs,
   * as when the suite threw while it enumerated, and its hits are dropped.
   */
  public static void finish(Object suite) {
    SuiteSetupWindow window = OPEN.get();
    if (window != null && window.suite == suite) {
      OPEN.remove();
      // no test ran after this setup
      ProbeRecorder.addSuiteSetupHits(window.close());
    }
    HITS.remove(suite);
    EnumerationWindow enumerationWindow = OPEN_ENUMERATION.get();
    if (enumerationWindow != null && enumerationWindow.suite == suite) {
      OPEN_ENUMERATION.remove();
      enumerationWindow.endEnumeration();
    }
  }

  /**
   * Ends the enumerations that did not end, once all tests of the process ran, so that the reports
   * they hold are sent with what they enumerated so far.
   *
   * @return how many reports they held
   */
  public static int endRunningEnumerations() {
    int held = 0;
    for (Enumeration enumeration : RUNNING) {
      held += enumeration.end();
    }
    return held;
  }

  /** Whether {@code window} is the window of a suite's setup or enumeration. */
  static boolean isSuiteWindow(CoverageWindow window) {
    return window instanceof SuiteSetupWindow || window instanceof EnumerationWindow;
  }

  /** The setup hits that a test in {@code suite} is credited with, or null if there are none. */
  @Nullable
  static Hits hitsOf(@Nullable Object suite) {
    return suite != null ? HITS.get(suite) : null;
  }

  /** Whether the setup of any suite in {@code hits} hit a probe. */
  public static boolean hasHits(@Nullable Hits hits) {
    for (Hits suiteHits = hits; suiteHits != null; suiteHits = suiteHits.outer) {
      if (!suiteHits.hits.isEmpty()) {
        return true;
      }
    }
    return false;
  }

  /** Whether a suite in {@code hits} credits its tests with its enumeration. */
  public static boolean creditsEnumeration(@Nullable Hits hits) {
    for (Hits suiteHits = hits; suiteHits != null; suiteHits = suiteHits.outer) {
      if (suiteHits.enumeration != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * Holds the report of a test credited with the enumerations of the suites in {@code hits} until
   * the last of them that did not end yet ends, which then gives the report to its sender.
   *
   * @return whether the report is held; if not, those enumerations ended, and the report can be
   *     built now with all of them (see {@link #enumerationHits})
   */
  public static boolean hold(@Nullable Hits hits, HeldReport report) {
    for (Hits suiteHits = hits; suiteHits != null; suiteHits = suiteHits.outer) {
      if (suiteHits.enumeration != null) {
        suiteHits.enumeration.hold(report);
      }
    }
    // an enumeration that ended meanwhile left the report to this call
    return report.holders.decrementAndGet() > 0;
  }

  /**
   * What the enumerations of the suites in {@code hits} ran so far, one record per class and suite:
   * all of it once they ended. The records do not change.
   */
  public static List<ClassHits> enumerationHits(@Nullable Hits hits) {
    List<ClassHits> enumerated = Collections.emptyList();
    for (Hits suiteHits = hits; suiteHits != null; suiteHits = suiteHits.outer) {
      List<ClassHits> suiteEnumerated =
          suiteHits.enumeration != null ? suiteHits.enumeration.hits : Collections.emptyList();
      if (enumerated.isEmpty()) {
        enumerated = suiteEnumerated;
      } else if (!suiteEnumerated.isEmpty()) {
        enumerated = new ArrayList<>(enumerated);
        enumerated.addAll(suiteEnumerated);
      }
    }
    return enumerated;
  }

  /**
   * Closes the window and gives its hits to the suite setup part of Shared and to the tests of the
   * suite.
   *
   * @return what the tests are credited with of the enumeration that follows, or null if they are
   *     not
   */
  @Nullable
  private Enumeration end() {
    List<ClassHits> hits = close();
    ProbeRecorder.addSuiteSetupHits(hits);
    Enumeration enumeration = null;
    if (creditsEnumeration) {
      enumeration = new Enumeration();
      RUNNING.add(enumeration);
    }
    Hits suiteHits =
        hits.isEmpty() && enumeration == null ? outerHits : new Hits(hits, outerHits, enumeration);
    if (suiteHits != null) {
      HITS.put(suite, suiteHits);
    }
    return enumeration;
  }

  /** What the setup of a suite hit, linked to what the setup of the suites around it hit. */
  public static final class Hits {
    public final List<ClassHits> hits;
    @Nullable public final Hits outer;

    /** What the suite's enumeration ran after its first hand-over, if its tests are credited. */
    @Nullable final Enumeration enumeration;

    Hits(List<ClassHits> hits, @Nullable Hits outer, @Nullable Enumeration enumeration) {
      this.hits = hits;
      this.outer = outer;
      this.enumeration = enumeration;
    }
  }

  /**
   * The report of a test that waits until the enumerations it is credited with ended, so that it is
   * credited with all of them.
   */
  public abstract static class HeldReport {

    /** Gives the reports that their enumerations released to whoever sends them. */
    public interface Sender {
      /**
       * Called with no lock held, on the thread that ended the last enumeration that held the
       * reports. Must not throw.
       */
      void send(List<HeldReport> reports);
    }

    private final Sender sender;

    /** The enumerations that hold the report, plus one until {@link #hold} returns. */
    private final AtomicInteger holders = new AtomicInteger(1);

    protected HeldReport(Sender sender) {
      this.sender = sender;
    }

    /** Gives each run of reports that have the same sender to that sender in one call. */
    static void send(List<HeldReport> reports) {
      int start = 0;
      while (start < reports.size()) {
        Sender sender = reports.get(start).sender;
        int end = start + 1;
        while (end < reports.size() && reports.get(end).sender == sender) {
          end++;
        }
        sender.send(reports.subList(start, end));
        start = end;
      }
    }
  }

  /** What a suite's thread runs between two hand-overs of the suite's enumeration. */
  private static final class EnumerationWindow extends CoverageWindow {
    final Object suite;
    final Enumeration enumeration;

    EnumerationWindow(Object suite, Enumeration enumeration) {
      this.suite = suite;
      this.enumeration = enumeration;
    }

    /** Closes the window into the enumeration and into the suite setup part of Shared. */
    void end() {
      List<ClassHits> hits = close();
      ProbeRecorder.addSuiteSetupHits(hits);
      enumeration.add(hits);
    }

    /** Closes the enumeration's last window, which ends the enumeration. */
    void endEnumeration() {
      end();
      enumeration.end();
    }
  }

  /**
   * What a suite's enumeration ran so far, one record per class, and the reports of its tests that
   * wait for it to end. The suite's thread adds to it; the suite's tests read it when they report,
   * from any thread.
   */
  static final class Enumeration {
    /** A record is not changed once it is in this list; a list is not changed once published. */
    private volatile List<ClassHits> hits = Collections.emptyList();

    /** The position in {@link #hits} of the record of each class. Used by the suite's thread. */
    private final Map<Integer, Integer> positions = new HashMap<>();

    /** The reports held until the enumeration ends; null once it ended. Guarded by this. */
    @Nullable private List<HeldReport> held = new ArrayList<>();

    /** Adds the records of a closed window, which nothing else changes. */
    void add(List<ClassHits> added) {
      List<ClassHits> current = hits;
      List<ClassHits> next = null;
      for (ClassHits record : added) {
        Integer position = positions.get(record.classId);
        if (position == null) {
          if (next == null) {
            next = new ArrayList<>(current);
          }
          positions.put(record.classId, next.size());
          next.add(record);
          continue;
        }
        ClassHits published = (next != null ? next : current).get(position);
        long[] union = unionIfLarger(published.probes, record.probes);
        if (union != null) {
          if (next == null) {
            next = new ArrayList<>(current);
          }
          next.set(position, new ClassHits(record.classId, record.instrumentedClass, union));
        }
      }
      if (next != null) {
        hits = next;
      }
    }

    /** Holds a report until the enumeration ends, unless it ended. */
    synchronized void hold(HeldReport report) {
      if (held != null) {
        report.holders.incrementAndGet();
        held.add(report);
      }
    }

    /**
     * Ends the enumeration, once its last window closed: a test that reports from now on is
     * credited with all of it. Gives the reports it held that no other enumeration holds to their
     * senders. Does nothing once it ended.
     *
     * @return how many reports it held
     */
    int end() {
      List<HeldReport> taken;
      synchronized (this) {
        taken = held;
        held = null;
      }
      if (taken == null) {
        return 0;
      }
      RUNNING.remove(this);
      List<HeldReport> released = new ArrayList<>(taken.size());
      for (HeldReport report : taken) {
        if (report.holders.decrementAndGet() == 0) {
          released.add(report);
        }
      }
      HeldReport.send(released);
      return taken.size();
    }

    /** The union of two probe sets, or null if {@code added} has no probe {@code probes} lacks. */
    @Nullable
    private static long[] unionIfLarger(long[] probes, long[] added) {
      for (int word = 0; word < added.length; word++) {
        if (word >= probes.length || (added[word] & ~probes[word]) != 0) {
          long[] union = Arrays.copyOf(probes, Math.max(probes.length, added.length));
          for (int rest = word; rest < added.length; rest++) {
            union[rest] |= added[rest];
          }
          return union;
        }
      }
      return null;
    }
  }
}
