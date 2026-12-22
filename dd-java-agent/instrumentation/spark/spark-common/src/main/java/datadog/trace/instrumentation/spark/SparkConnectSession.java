package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTraceId;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;

/**
 * State of one Spark Connect client session, reported as its own {@code spark.application} span
 * from the session's start to its close. The span is built when the session closes; the session's
 * spans nest under it through {@link #spanContext}.
 *
 * <p>Not thread-safe: callers must hold the listener monitor.
 */
final class SparkConnectSession {
  // Spark Connect server events (Spark 3.5+). Their classes are not on spark-common's compile
  // classpath, so the listener matches them by name and reads their accessors reflectively.
  static final String EVENT_PREFIX = "org.apache.spark.sql.connect.service.SparkListenerConnect";
  static final String SESSION_STARTED_EVENT = EVENT_PREFIX + "SessionStarted";
  static final String SESSION_CLOSED_EVENT = EVENT_PREFIX + "SessionClosed";
  static final String OPERATION_FAILED_EVENT = EVENT_PREFIX + "OperationFailed";

  // Spark Connect tags every job of an operation with
  // "SparkConnect_OperationTag_User_<userId>_Session_<sessionId>_Operation_<operationId>" in the
  // spark.job.tags local property (ExecuteJobTag in ExecuteHolder.scala). The session and operation
  // IDs are UUIDs, but the user ID is free text, so the tag is parsed from the end.
  private static final String JOB_TAGS_PROPERTY = "spark.job.tags";
  private static final String OPERATION_TAG_PREFIX = "SparkConnect_OperationTag_User_";
  private static final String SESSION_MARKER = "_Session_";
  private static final String OPERATION_MARKER = "_Operation_";

  final String sessionId;

  /** The session's user, or null when the listener did not see the session start. */
  final String userId;

  final long startTimeMs;

  final SparkApplicationRollup rollup;

  /** Synthetic parent for the session's spans; null until the session's first job. */
  private PredeterminedTraceIdContext spanContext;

  /** OpenLineage parent read from the session's first job, or null. */
  private OpenlineageParentContext openlineageParent;

  /** {@code spark.datadog.tags.*} values shared by every job of the session so far. */
  private Map<String, String> commonTags;

  /** Latest event time seen for the session: its start, its jobs, and its failed operations. */
  private long lastActivityMs;

  SparkConnectSession(String sessionId, String userId, long startTimeMs, int currentExecutorCount) {
    this.sessionId = sessionId;
    this.userId = userId;
    this.startTimeMs = startTimeMs;
    this.rollup = new SparkApplicationRollup(currentExecutorCount);
    this.lastActivityMs = startTimeMs;
  }

  /** Records activity at {@code timeMs}; events can reach the bus slightly out of time order. */
  void touch(long timeMs) {
    lastActivityMs = Math.max(lastActivityMs, timeMs);
  }

  long lastActivityMs() {
    return lastActivityMs;
  }

  /** Reserves the session span's identity at the session's first job. */
  void open(DDTraceId traceId, long spanId, OpenlineageParentContext openlineageParent) {
    spanContext = new PredeterminedTraceIdContext(traceId, spanId);
    this.openlineageParent = openlineageParent;
  }

  /** True once the session has run a job; sessions that never do emit no span. */
  boolean isOpen() {
    return spanContext != null;
  }

  PredeterminedTraceIdContext spanContext() {
    return spanContext;
  }

  OpenlineageParentContext openlineageParent() {
    return openlineageParent;
  }

  /** Keeps only the tags that this job shares, with the same value, with every earlier job. */
  void retainCommonTags(Map<String, String> jobTags) {
    if (commonTags == null) {
      commonTags = jobTags;
    } else {
      commonTags.entrySet().removeIf(e -> !e.getValue().equals(jobTags.get(e.getKey())));
    }
  }

  Map<String, String> commonTags() {
    return commonTags != null ? commonTags : Collections.<String, String>emptyMap();
  }

  /** Returns the Connect session ID from a job's {@code spark.job.tags}, or null. */
  static String sessionIdFromJobProperties(Properties properties) {
    String jobTags = properties != null ? properties.getProperty(JOB_TAGS_PROPERTY) : null;
    if (jobTags == null) {
      return null;
    }
    int start = 0;
    while (start < jobTags.length()) {
      int end = jobTags.indexOf(',', start);
      if (end < 0) {
        end = jobTags.length();
      }
      String sessionId = sessionIdFromJobTag(jobTags.substring(start, end));
      if (sessionId != null) {
        return sessionId;
      }
      start = end + 1;
    }
    return null;
  }

  /** Returns the session ID from one Connect operation tag, or null if it is not one. */
  static String sessionIdFromJobTag(String tag) {
    if (tag == null || !tag.startsWith(OPERATION_TAG_PREFIX)) {
      return null;
    }
    int operation = tag.lastIndexOf(OPERATION_MARKER);
    if (operation < 0) {
      return null;
    }
    int session = tag.lastIndexOf(SESSION_MARKER, operation - 1);
    if (session < OPERATION_TAG_PREFIX.length() - 1) {
      return null;
    }
    int sessionStart = session + SESSION_MARKER.length();
    return operation > sessionStart ? tag.substring(sessionStart, operation) : null;
  }
}
