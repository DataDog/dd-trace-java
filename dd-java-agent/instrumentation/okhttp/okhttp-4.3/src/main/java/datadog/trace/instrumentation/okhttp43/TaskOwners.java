package datadog.trace.instrumentation.okhttp43;

import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import datadog.trace.api.civisibility.coverage.TaskOwner;
import datadog.trace.bootstrap.ContextStore;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;
import okhttp3.internal.concurrent.Task;

/**
 * The coverage owners of OkHttp tasks, one slot per task. A caller that schedules a task puts the
 * owner of its code in the slot, replacing the owner of an earlier schedule. A run takes the owner
 * out, and gives it back when the runner schedules the task again, unless a caller scheduled it
 * meanwhile. A run that ends the task, by returning -1 or by a throw, leaves the slot empty.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class TaskOwners {

  private TaskOwners() {}

  /** A caller schedules the task, rather than the runner after a run. */
  public static void scheduled(ContextStore<Task, AtomicReference> slots, Task task) {
    if (!TaskOwner.isEnabled()) {
      return;
    }
    TaskOwner owner = ProbeRecorder.taskOwner();
    if (owner != null) {
      slots.getOrCreate(task, NewSlot.INSTANCE).set(owner);
    }
  }

  /**
   * A run of the task starts.
   *
   * @return the owner the run takes, or null if the task has none
   */
  @Nullable
  public static TaskOwner take(ContextStore<Task, AtomicReference> slots, Task task) {
    AtomicReference<TaskOwner> slot = slots.get(task);
    return slot != null ? slot.getAndSet(null) : null;
  }

  /** A run that took {@code owner} returned a delay, after which the runner runs the task again. */
  public static void giveBack(
      ContextStore<Task, AtomicReference> slots, Task task, TaskOwner owner) {
    AtomicReference<TaskOwner> slot = slots.get(task);
    if (slot != null) {
      slot.compareAndSet(null, owner);
    }
  }

  static final class NewSlot implements ContextStore.Factory<AtomicReference> {
    static final NewSlot INSTANCE = new NewSlot();

    @Override
    public AtomicReference create() {
      return new AtomicReference<TaskOwner>();
    }
  }
}
