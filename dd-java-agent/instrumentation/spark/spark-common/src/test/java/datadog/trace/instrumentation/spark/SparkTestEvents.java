package datadog.trace.instrumentation.spark;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import org.apache.spark.Success$;
import org.apache.spark.TaskState;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.JobFailed;
import org.apache.spark.scheduler.JobSucceeded$;
import org.apache.spark.scheduler.SparkListenerApplicationStart;
import org.apache.spark.scheduler.SparkListenerExecutorAdded;
import org.apache.spark.scheduler.SparkListenerJobEnd;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.SparkListenerStageCompleted;
import org.apache.spark.scheduler.SparkListenerStageSubmitted;
import org.apache.spark.scheduler.SparkListenerTaskEnd;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.scheduler.TaskInfo;
import org.apache.spark.scheduler.TaskLocality;
import org.apache.spark.scheduler.cluster.ExecutorInfo;
import org.apache.spark.sql.execution.SQLExecution;
import org.apache.spark.storage.RDDInfo;
import scala.Option;
import scala.collection.JavaConverters;

/** Spark listener event builders for Spark 2.4 / Scala 2.12, the spark-common test classpath. */
final class SparkTestEvents {
  private SparkTestEvents() {}

  /** The Spark 2.4 constructor: spark-common compiles its tests against Spark 2.4. */
  static SparkListenerApplicationStart applicationStart(String appName) {
    return new SparkListenerApplicationStart(
        appName, Option.apply("app-id"), 50_000L, "some_user", Option.empty(), Option.empty());
  }

  static Properties withSql(Properties p, long executionId) {
    p.setProperty(SQLExecution.EXECUTION_ID_KEY(), Long.toString(executionId));
    return p;
  }

  private static StageInfo stageInfo(int stageId) {
    return new StageInfo(
        stageId,
        0,
        "stage",
        1,
        JavaConverters.asScalaBuffer(Collections.<RDDInfo>emptyList()),
        JavaConverters.asScalaBuffer(Collections.<Object>emptyList()),
        "details",
        null,
        null);
  }

  static SparkListenerJobStart jobStart(int jobId, long timeMs, Properties props, int... stageIds) {
    List<StageInfo> infos = new ArrayList<>();
    for (int id : stageIds) {
      infos.add(stageInfo(id));
    }
    return new SparkListenerJobStart(jobId, timeMs, JavaConverters.asScalaBuffer(infos), props);
  }

  static SparkListenerJobEnd jobSucceeded(int jobId, long timeMs) {
    return new SparkListenerJobEnd(jobId, timeMs, JobSucceeded$.MODULE$);
  }

  static SparkListenerJobEnd jobFailed(int jobId, long timeMs, String message) {
    return new SparkListenerJobEnd(jobId, timeMs, new JobFailed(new RuntimeException(message)));
  }

  static SparkListenerStageSubmitted stageSubmitted(int stageId, long timeMs, Properties props) {
    StageInfo s = stageInfo(stageId);
    s.submissionTime_$eq(Option.<Object>apply(timeMs));
    return new SparkListenerStageSubmitted(s, props);
  }

  static SparkListenerStageCompleted stageCompleted(int stageId, long timeMs) {
    StageInfo s = stageInfo(stageId);
    s.completionTime_$eq(Option.<Object>apply(timeMs));
    return new SparkListenerStageCompleted(s);
  }

  static SparkListenerTaskEnd taskEnd(int stageId, long launchMs, long finishMs, long runTimeMs) {
    TaskInfo info =
        new TaskInfo(0L, 0, 0, launchMs, "exec-1", "host", TaskLocality.PROCESS_LOCAL(), false);
    info.markFinished(TaskState.FINISHED(), finishMs);
    TaskMetrics metrics = new TaskMetrics();
    metrics.setExecutorRunTime(runTimeMs);
    return new SparkListenerTaskEnd(stageId, 0, "ResultTask", Success$.MODULE$, info, metrics);
  }

  static SparkListenerExecutorAdded executorAdded(long timeMs, String id, int cores) {
    return new SparkListenerExecutorAdded(
        timeMs,
        id,
        new ExecutorInfo("host", cores, new scala.collection.immutable.HashMap<String, String>()));
  }
}
