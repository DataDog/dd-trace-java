package datadog.trace.bootstrap.instrumentation.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Thread hooks that record the calls they get; the optional ones are driven by the fields. */
final class RecordingThreadHooks implements LogicalTasks.ThreadHooks {
  final List<String> calls = Collections.synchronizedList(new ArrayList<>());
  // per splitOpenSegment call: waiting, parkTicks, unparker
  final List<Object[]> splits = Collections.synchronizedList(new ArrayList<>());
  volatile LogicalTask openSegment;
  volatile boolean endsCallerWait;

  @Override
  public void onMount() {
    calls.add("mount");
  }

  @Override
  public void onUnmount() {
    calls.add("unmount");
  }

  @Override
  public void beforeUnmount() {
    calls.add("beforeUnmount");
  }

  @Override
  public LogicalTask completingTask(LogicalTraceState trace) {
    return null;
  }

  @Override
  public LogicalTask beginWait() {
    return null;
  }

  @Override
  public void endWait(LogicalTask waiting) {
    calls.add("endWait");
  }

  @Override
  public LogicalTask openSegmentTask() {
    return openSegment;
  }

  @Override
  public void splitOpenSegment(LogicalTask waiting, long parkTicks, LogicalTask unparker) {
    splits.add(new Object[] {waiting, parkTicks, unparker});
  }

  @Override
  public boolean endCallerWait(LogicalTask call) {
    calls.add("endCallerWait");
    return endsCallerWait;
  }
}
