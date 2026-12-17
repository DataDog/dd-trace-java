package datadog.trace.instrumentation.spark;

import datadog.trace.api.time.TimeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.apache.spark.SparkConf;
import org.apache.spark.executor.TaskMetrics;
import org.apache.spark.scheduler.SparkListenerJobStart;
import org.apache.spark.scheduler.StageInfo;
import org.apache.spark.sql.execution.SparkPlanInfo;
import org.apache.spark.sql.execution.metric.SQLMetricInfo;
import org.apache.spark.util.AccumulatorV2;
import scala.collection.JavaConverters;

/** Concrete Scala 2.12 listener with real stage handling and an injected clock. */
final class TestSparkListener extends AbstractDatadogSparkListener {
  TestSparkListener(SparkConf conf, TimeSource clock) {
    super(conf, "app-id", "2.4.0", clock);
  }

  @Override
  protected String getSparkJobName(SparkListenerJobStart jobStart) {
    return "job";
  }

  @Override
  protected ArrayList<Integer> getSparkJobStageIds(SparkListenerJobStart jobStart) {
    ArrayList<Integer> ids = new ArrayList<>();
    for (StageInfo s : JavaConverters.seqAsJavaList(jobStart.stageInfos())) {
      ids.add(s.stageId());
    }
    return ids;
  }

  @Override
  protected int getStageCount(SparkListenerJobStart jobStart) {
    return jobStart.stageInfos().length();
  }

  @Override
  protected Collection<SparkPlanInfo> getPlanInfoChildren(SparkPlanInfo info) {
    return Collections.emptyList();
  }

  @Override
  protected List<SQLMetricInfo> getPlanInfoMetrics(SparkPlanInfo info) {
    return Collections.emptyList();
  }

  @Override
  protected int[] getStageParentIds(StageInfo info) {
    return new int[0];
  }

  @Override
  protected List<AccumulatorV2> getExternalAccumulators(TaskMetrics metrics) {
    return Collections.emptyList();
  }
}
