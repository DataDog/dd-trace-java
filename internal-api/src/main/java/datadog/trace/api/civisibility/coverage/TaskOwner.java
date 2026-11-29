package datadog.trace.api.civisibility.coverage;

import datadog.trace.api.Config;
import javax.annotation.Nullable;

/**
 * The coverage owner of a task, taken when the task is submitted: the window that owned the code
 * that submitted it, or Shared. The task's code belongs to that window while it is open, and to
 * Shared once it has closed or stopped taking other threads. Each window has one owner object,
 * which loses the window then, so an owner that a task keeps, even one that never runs, holds no
 * closed window.
 *
 * <p>Executor integrations take an owner only while {@link #isEnabled}; until then they work as
 * without line probes. A process whose configuration does not ask for line probes never takes one.
 */
public final class TaskOwner {

  /** The owner of tasks that code no open window owns submits. */
  public static final TaskOwner SHARED = new TaskOwner(null);

  /** Whether the configuration asks for line probes; when false, the JIT drops the checks. */
  private static final boolean LINE_PROBES_CONFIGURED =
      Config.get().isCiVisibilityCoverageLineProbesEnabled();

  private static volatile boolean enabled;

  @Nullable private volatile CoverageWindow window;

  TaskOwner(@Nullable CoverageWindow window) {
    this.window = window;
  }

  /** Called once line probes are inserted; until then {@link #isEnabled} is false. */
  public static void enable() {
    enabled = true;
  }

  /** Whether executor integrations take the owners of the tasks they hand over. */
  public static boolean isEnabled() {
    return LINE_PROBES_CONFIGURED && enabled;
  }

  /** The window while it is open, or null for Shared. */
  @Nullable
  CoverageWindow window() {
    CoverageWindow current = window;
    return current != null && !current.isClosed() ? current : null;
  }

  /** Called when the window closes. */
  void clear() {
    window = null;
  }
}
