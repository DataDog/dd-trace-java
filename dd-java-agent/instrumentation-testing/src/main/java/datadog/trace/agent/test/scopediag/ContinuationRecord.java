package datadog.trace.agent.test.scopediag;

import datadog.trace.api.DDTraceId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/** Records a continuation's capture, activations, scopes, and resolution. */
public final class ContinuationRecord {
  public final long seq;
  public final DDTraceId traceId;
  public final long spanId;
  public final String spanName;
  public final byte source;

  /** {@code true} when capture was not observed, so this window does not own final resolution. */
  public final boolean orphan;

  private final ScopeEvent capture;
  private final List<ScopeEvent> resumes = new ArrayList<>(1);
  private final List<ScopeEvent> failedActivations = new ArrayList<>(0);
  private ScopeEvent terminal;
  private boolean duplicateTerminalAttempt;
  private final List<ScopeEvent> extraTerminals = new ArrayList<>(0);
  private final List<Long> scopeRecordSeqs = new ArrayList<>(1);

  ContinuationRecord(
      long seq,
      DDTraceId traceId,
      long spanId,
      String spanName,
      byte source,
      boolean orphan,
      ScopeEvent capture) {
    this.seq = seq;
    this.traceId = traceId;
    this.spanId = spanId;
    this.spanName = spanName;
    this.source = source;
    this.orphan = orphan;
    this.capture = capture;
  }

  synchronized void addResume(ScopeEvent event) {
    resumes.add(event);
  }

  synchronized void addFailedActivation(ScopeEvent event) {
    failedActivations.add(event);
  }

  /** Retains the first resolution and any additional cleanup attempts in callback order. */
  synchronized void setTerminalOrExtra(ScopeEvent event) {
    setTerminalOrExtra(event, false);
  }

  synchronized void setTerminalOrExtra(ScopeEvent event, boolean duplicateAttempt) {
    // Counter underflow can prove duplicate cleanup before the first close's advice arrives.
    duplicateTerminalAttempt |= duplicateAttempt;
    if (terminal == null) {
      terminal = event;
    } else {
      // The recorder filters legitimate overlapping scope closes before they reach this record.
      duplicateTerminalAttempt |= event.type == ScopeEvent.Type.RESOLVE_FINISH;
      extraTerminals.add(event);
    }
  }

  synchronized void linkScope(long scopeSeq) {
    scopeRecordSeqs.add(scopeSeq);
  }

  synchronized ContinuationRecord snapshot() {
    ContinuationRecord copy =
        new ContinuationRecord(
            seq,
            traceId,
            spanId,
            spanName,
            source,
            orphan,
            capture == null ? null : capture.snapshot());
    for (ScopeEvent event : resumes) {
      copy.resumes.add(event.snapshot());
    }
    for (ScopeEvent event : failedActivations) {
      copy.failedActivations.add(event.snapshot());
    }
    if (terminal != null) {
      copy.setTerminalOrExtra(terminal.snapshot(), duplicateTerminalAttempt);
    }
    for (ScopeEvent event : extraTerminals) {
      copy.extraTerminals.add(event.snapshot());
    }
    copy.scopeRecordSeqs.addAll(scopeRecordSeqs);
    return copy;
  }

  public synchronized ScopeEvent capture() {
    return capture;
  }

  public synchronized List<ScopeEvent> resumes() {
    return new ArrayList<>(resumes);
  }

  public synchronized List<ScopeEvent> failedActivations() {
    return new ArrayList<>(failedActivations);
  }

  public synchronized ScopeEvent terminal() {
    return terminal;
  }

  public synchronized List<ScopeEvent> extraTerminals() {
    return new ArrayList<>(extraTerminals);
  }

  public synchronized List<Long> scopeRecordSeqs() {
    return new ArrayList<>(scopeRecordSeqs);
  }

  public synchronized boolean isResolved() {
    return terminal != null || !failedActivations.isEmpty();
  }

  public synchronized ContinuationStatus status() {
    if (terminal != null) {
      return terminal.type == ScopeEvent.Type.RESOLVE_RELEASE
          ? ContinuationStatus.RELEASED
          : ContinuationStatus.FINISHED;
    }
    if (!failedActivations.isEmpty()) {
      return ContinuationStatus.RESOLVED;
    }
    return orphan ? ContinuationStatus.EXTERNAL : ContinuationStatus.LEAKED;
  }

  /** Derives failures, including events after {@code rootWrittenNanos} when provided. */
  public synchronized EnumSet<ScopeDiagnosticsCheck> failures(Long rootWrittenNanos) {
    EnumSet<ScopeDiagnosticsCheck> failures = EnumSet.noneOf(ScopeDiagnosticsCheck.class);
    if (!orphan && !isResolved()) {
      failures.add(ScopeDiagnosticsCheck.LEAKED);
    }
    if (duplicateTerminalAttempt) {
      failures.add(ScopeDiagnosticsCheck.DOUBLE_FINISH);
    } else if (!extraTerminals.isEmpty()) {
      failures.add(ScopeDiagnosticsCheck.OVERLAPPING_RELEASE);
    }
    // Cleanup entry timestamps do not order resolution against concurrent successful resumes.
    if (!failedActivations.isEmpty()) {
      failures.add(ScopeDiagnosticsCheck.ACTIVATE_AFTER_RESOLVE);
    }
    if (rootWrittenNanos != null
        && (laterThan(terminal, rootWrittenNanos) || laterThan(resumes, rootWrittenNanos))) {
      failures.add(ScopeDiagnosticsCheck.LATE_FINISH);
    }
    return failures;
  }

  /** {@code true} when capture and any resume/terminal happened on different threads. */
  public synchronized boolean threadHandoff() {
    if (capture == null) {
      return false;
    }
    String captureThread = capture.threadName;
    for (ScopeEvent r : resumes) {
      if (!captureThread.equals(r.threadName)) {
        return true;
      }
    }
    return terminal != null && !captureThread.equals(terminal.threadName);
  }

  /** Nanos between capture and the first resume, or {@code null} if not both observed. */
  public synchronized Long captureToFirstResumeNanos() {
    if (capture == null || resumes.isEmpty()) {
      return null;
    }
    long firstResumeNanos = Long.MAX_VALUE;
    for (ScopeEvent resume : resumes) {
      firstResumeNanos = Math.min(firstResumeNanos, resume.nanos);
    }
    return firstResumeNanos - capture.nanos;
  }

  /** Nanos between capture and the terminal resolution, or {@code null} if not both observed. */
  public synchronized Long ageAtTerminalNanos() {
    if (capture == null || terminal == null) {
      return null;
    }
    return terminal.nanos - capture.nanos;
  }

  /** Earliest known event time for ordering the timeline. */
  public synchronized long firstNanos() {
    long min = capture != null ? capture.nanos : Long.MAX_VALUE;
    for (ScopeEvent e : resumes) {
      min = Math.min(min, e.nanos);
    }
    for (ScopeEvent e : failedActivations) {
      min = Math.min(min, e.nanos);
    }
    if (terminal != null) {
      min = Math.min(min, terminal.nanos);
    }
    for (ScopeEvent e : extraTerminals) {
      min = Math.min(min, e.nanos);
    }
    return min;
  }

  public String sourceName() {
    return ScopeSources.name(source);
  }

  private static boolean laterThan(ScopeEvent event, long nanos) {
    return event != null && event.nanos > nanos;
  }

  private static boolean laterThan(List<ScopeEvent> events, long nanos) {
    for (ScopeEvent e : events) {
      if (e.nanos > nanos) {
        return true;
      }
    }
    return false;
  }
}
