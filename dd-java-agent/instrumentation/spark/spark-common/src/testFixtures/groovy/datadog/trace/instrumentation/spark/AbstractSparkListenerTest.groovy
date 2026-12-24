package datadog.trace.instrumentation.spark

import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_SPARK_SPAN_LINKS_ENABLED
import static datadog.trace.bootstrap.instrumentation.api.AgentSpanLink.SAMPLED_FLAG

import com.datadoghq.sketch.ddsketch.DDSketchProtoBinding
import com.datadoghq.sketch.ddsketch.proto.DDSketch
import com.datadoghq.sketch.ddsketch.store.CollapsingLowestDenseStore
import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.api.DDTags
import datadog.trace.api.DDTraceId
import datadog.trace.api.ProcessTags
import org.apache.spark.SparkConf
import org.apache.spark.Success$
import org.apache.spark.executor.TaskMetrics
import org.apache.spark.scheduler.AccumulableInfo
import org.apache.spark.scheduler.JobSucceeded$
import org.apache.spark.scheduler.SparkListenerApplicationEnd
import org.apache.spark.scheduler.SparkListenerApplicationStart
import org.apache.spark.scheduler.SparkListenerExecutorAdded
import org.apache.spark.scheduler.SparkListenerExecutorRemoved
import org.apache.spark.scheduler.SparkListenerInterface
import org.apache.spark.scheduler.SparkListenerJobEnd
import org.apache.spark.scheduler.SparkListenerJobStart
import org.apache.spark.scheduler.SparkListenerStageCompleted
import org.apache.spark.scheduler.SparkListenerStageSubmitted
import org.apache.spark.scheduler.SparkListenerTaskEnd
import org.apache.spark.scheduler.StageInfo
import org.apache.spark.scheduler.TaskInfo
import org.apache.spark.scheduler.TaskLocality
import org.apache.spark.scheduler.cluster.ExecutorInfo
import org.apache.spark.sql.execution.SQLExecution
import org.apache.spark.sql.execution.ui.SparkListenerSQLExecutionEnd
import org.apache.spark.storage.RDDInfo
import scala.Option
import scala.collection.immutable.HashMap
import scala.collection.immutable.Seq

import scala.collection.JavaConverters

abstract class AbstractSparkListenerTest extends InstrumentationSpecification {

  protected abstract AbstractDatadogSparkListener getTestDatadogSparkListener()
  protected abstract AbstractDatadogSparkListener getTestDatadogSparkListener(SparkConf conf)

  protected applicationStartEvent(time=0L) {
    // Constructor of SparkListenerApplicationStart changed starting spark 3.0
    if (TestSparkComputation.getSparkVersion() < "3") {
      return new SparkListenerApplicationStart(
        "some_app_name",
        Option.apply("some_app_id"),
        time,
        "some_user",
        Option.apply("1"),
        Option.empty()
        )
    }

    return new SparkListenerApplicationStart(
      "some_app_name",
      Option.apply("some_app_id"),
      time,
      "some_user",
      Option.apply("1"),
      Option.empty(),
      Option.empty()
      )
  }

  protected applicationEndEvent(Long time) {
    // Constructor of SparkListenerApplicationEnd gained an exitCode parameter starting spark 4.0
    if (TestSparkComputation.getSparkVersion() < "4") {
      return new SparkListenerApplicationEnd(time)
    }

    return new SparkListenerApplicationEnd(time, Option.empty())
  }

  protected jobStartEvent(Integer jobId, Long time, ArrayList<Integer> stageIds) {
    def stageInfos = stageIds.collect { stageId ->
      createStageInfo(stageId)
    }

    return new SparkListenerJobStart(
      jobId,
      time,
      JavaConverters.asScalaBuffer(stageInfos).toSeq(),
      null
      )
  }

  protected createStageInfo(Integer stageId) {
    if (TestSparkComputation.getSparkVersion() < "3") {
      return new StageInfo(
        stageId,
        0,
        "stage_name",
        0,
        JavaConverters.asScalaBuffer([]).toSeq() as Seq<RDDInfo>,
        JavaConverters.asScalaBuffer([]).toSeq() as Seq<Integer>,
        "stage_details",
        null as TaskMetrics,
        null
        )
    }

    if (TestSparkComputation.getSparkVersion() < "3.3") {
      return new StageInfo(
        stageId,
        0,
        "stage_name",
        0,
        JavaConverters.asScalaBuffer([]).toSeq() as Seq<RDDInfo>,
        JavaConverters.asScalaBuffer([]).toSeq() as Seq<Integer>,
        "stage_details",
        null as TaskMetrics,
        null,
        Option.apply(),
        0,
        )
    }

    return new StageInfo(
      stageId,
      0,
      "stage_name",
      0,
      JavaConverters.asScalaBuffer([]).toSeq() as Seq<RDDInfo>,
      JavaConverters.asScalaBuffer([]).toSeq() as Seq<Integer>,
      "stage_details",
      null as TaskMetrics,
      null,
      Option.apply(),
      0,
      false,
      0
      )
  }

  protected jobEndEvent(Integer jobId, Long time) {
    return new SparkListenerJobEnd(jobId, time, JobSucceeded$.MODULE$)
  }

  protected jobFailedEvent(Integer jobId, Long time, String errorMessage) {
    def exception = new RuntimeException(errorMessage)
    def jobFailed = new org.apache.spark.scheduler.JobFailed(exception)
    return new SparkListenerJobEnd(jobId, time, jobFailed)
  }

  protected stageSubmittedEvent(Integer stageId, Long time) {
    def stageInfo = createStageInfo(stageId)
    stageInfo.submissionTime = Option.apply(time)

    return new SparkListenerStageSubmitted(stageInfo, null)
  }

  protected stageCompletedEvent(Integer stageId, Long time) {
    def stageInfo = createStageInfo(stageId)
    stageInfo.completionTime = Option.apply(time)
    return new SparkListenerStageCompleted(stageInfo)
  }

  protected taskEndEvent(Integer stageId, Long launchTime, Long executorTime, Long deserializeTime = 0L, Long resultSerializeTime = 0L, Long peakExecutionMemory = 0L) {
    def taskInfo = new TaskInfo(
      0,
      0,
      0,
      launchTime,
      "some_executor_id",
      "some_host",
      TaskLocality.PROCESS_LOCAL(),
      false
      )

    def taskMetrics = new TaskMetrics()
    taskMetrics.setExecutorRunTime(executorTime)
    taskMetrics.setExecutorDeserializeTime(deserializeTime)
    taskMetrics.setResultSerializationTime(resultSerializeTime)
    taskMetrics.incPeakExecutionMemory(peakExecutionMemory)

    if (TestSparkComputation.getSparkVersion() < "3") {
      return new SparkListenerTaskEnd(
        stageId,
        0,
        "task_type",
        Success$.MODULE$,
        taskInfo,
        taskMetrics
        )
    }

    return new SparkListenerTaskEnd(
      stageId,
      0,
      "task_type",
      Success$.MODULE$,
      taskInfo,
      null,
      taskMetrics
      )
  }

  protected executorAddedEvent(time=0L, executorId="executor-0", totalCores=0) {
    new SparkListenerExecutorAdded(
      time,
      executorId,
      new ExecutorInfo(
      "some_host",
      totalCores,
      new HashMap<String, String>()
      )
      )
  }

  protected executorRemovedEvent(time=0L, executorId="0") {
    new SparkListenerExecutorRemoved(
      time,
      executorId,
      "some_reason"
      )
  }

  protected sqlStageSubmittedEvent(Integer stageId, Long time, Long sqlExecutionId) {
    def stageInfo = stageSubmittedEvent(stageId, time).stageInfo()
    def properties = new Properties()
    properties.setProperty(SQLExecution.EXECUTION_ID_KEY(), sqlExecutionId.toString())
    return new SparkListenerStageSubmitted(stageInfo, properties)
  }

  protected stageCompletedEvent(Integer stageId, Long time, List<Long> accumulatorIds) {
    def stageInfo = stageCompletedEvent(stageId, time).stageInfo()
    accumulatorIds.each { Long id ->
      stageInfo.accumulables().put(id, new AccumulableInfo(
        id, Option.apply("acc"), Option.empty(), Option.empty(), false, false, Option.empty()))
    }
    return new SparkListenerStageCompleted(stageInfo)
  }

  protected sqlExecutionEndEvent(Long executionId, Long time) {
    // Spark 3.4 added an errorMessage parameter.
    if (TestSparkComputation.getSparkVersion() < "3.4") {
      return new SparkListenerSQLExecutionEnd(executionId, time)
    }
    return new SparkListenerSQLExecutionEnd(executionId, time, Option.empty())
  }

  protected listenerField(AbstractDatadogSparkListener listener, String name) {
    def field = AbstractDatadogSparkListener.getDeclaredField(name)
    field.setAccessible(true)
    return field.get(listener)
  }

  def "accumulator lookups survive SQL end and late stage completion"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    def accumulators = listenerField(listener, "accumulatorToStageID")
    def stages = listenerField(listener, "stageToJob")

    when:
    listener.onJobStart(jobStartEvent(128, 1900L, [1, 2]))
    listener.onStageSubmitted(sqlStageSubmittedEvent(1, 2000L, 7L))
    listener.onStageCompleted(stageCompletedEvent(1, 2100L, [100L, 101L]))
    listener.onStageSubmitted(sqlStageSubmittedEvent(2, 2200L, 7L))
    listener.onStageCompleted(stageCompletedEvent(2, 2300L, [102L]))

    listener.onJobStart(jobStartEvent(129, 2300L, [3]))
    listener.onStageSubmitted(sqlStageSubmittedEvent(3, 2300L, 8L))
    listener.onStageCompleted(stageCompletedEvent(3, 2400L, [103L]))
    listener.onJobEnd(jobEndEvent(128, 2400L))

    then:
    accumulators == [100L: 1, 101L: 1, 102L: 2, 103L: 3]
    stages == [3: 129]

    when:
    // An adaptive SQL execution can submit another job after the first job ends.
    listener.onJobStart(jobStartEvent(130, 2500L, [4, 5]))
    listener.onStageSubmitted(sqlStageSubmittedEvent(4, 2500L, 7L))
    listener.onStageCompleted(stageCompletedEvent(4, 2600L, [104L]))
    listener.onStageSubmitted(sqlStageSubmittedEvent(5, 2600L, 7L))
    def lateStageSpan = listenerField(listener, "stageSpans").values().first()
    listener.onJobEnd(jobEndEvent(130, 2700L))

    then:
    accumulators == [100L: 1, 101L: 1, 102L: 2, 103L: 3, 104L: 4]
    stages == [3: 129]

    when:
    listener.onOtherEvent(sqlExecutionEndEvent(7L, 2800L))

    then:
    accumulators == [100L: 1, 101L: 1, 102L: 2, 103L: 3, 104L: 4]
    !lateStageSpan.isFinished()

    when:
    listener.onStageCompleted(stageCompletedEvent(5, 2850L, [105L]))

    then:
    accumulators == [100L: 1, 101L: 1, 102L: 2, 103L: 3, 104L: 4, 105L: 5]
    lateStageSpan.isFinished()
    listenerField(listener, "stageSpans").isEmpty()
    listenerField(listener, "stageProperties").isEmpty()
    listenerField(listener, "stageMetrics").isEmpty()

    when:
    listener.onJobEnd(jobEndEvent(129, 2900L))
    listener.onOtherEvent(sqlExecutionEndEvent(8L, 3000L))
    listener.onApplicationEnd(applicationEndEvent(3100L))

    then:
    accumulators == [100L: 1, 101L: 1, 102L: 2, 103L: 3, 104L: 4, 105L: 5]
    stages.isEmpty()
    listenerField(listener, "jobToStageIds").isEmpty()
  }

  def "RDD-only jobs retain bounded accumulator lookups across job end"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))

    when:
    listener.onJobStart(jobStartEvent(128, 1900L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 2000L))
    listener.onStageCompleted(stageCompletedEvent(1, 2100L, [100L]))

    then:
    listenerField(listener, "accumulatorToStageID") == [100L: 1]

    when:
    listener.onJobEnd(jobEndEvent(128, 2200L))
    listener.onApplicationEnd(applicationEndEvent(2300L))

    then:
    listenerField(listener, "stageToJob").isEmpty()
    listenerField(listener, "accumulatorToStageID") == [100L: 1]
  }

  def "shared stages finish after the job owning their lookup ends"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(128, 1900L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 2000L))
    def stageSpan = listenerField(listener, "stageSpans").values().first()

    when:
    listener.onJobStart(jobStartEvent(129, 2050L, [1]))
    listener.onJobEnd(jobFailedEvent(129, 2100L, "cancelled shared-stage job"))

    then:
    listenerField(listener, "stageToJob").isEmpty()
    !stageSpan.isFinished()

    when:
    listener.onTaskEnd(taskEndEvent(1, 2000L, 200L))
    listener.onStageCompleted(stageCompletedEvent(1, 2200L, [100L]))

    then:
    stageSpan.isFinished()
    stageSpan.getTag("spark.executor_run_time") == 200L
    listenerField(listener, "stageSpans").isEmpty()
    listenerField(listener, "stageProperties").isEmpty()
    listenerField(listener, "stageMetrics").isEmpty()
    listenerField(listener, "stageToDatabricksTaskRun").isEmpty()
    listenerField(listener, "jobMetrics").isEmpty()
    listenerField(listener, "accumulatorToStageID") == [100L: 1]

    cleanup:
    listener.onJobEnd(jobEndEvent(128, 2300L))
    listener.onApplicationEnd(applicationEndEvent(2400L))
  }

  def "job end preserves a later job's stage claims and ignores unknown jobs"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(128, 1900L, [1, 2]))
    listener.onJobStart(jobStartEvent(129, 2000L, [2, 3]))
    def stages = listenerField(listener, "stageToJob")
    def jobs = listenerField(listener, "jobToStageIds")

    when:
    listener.onJobEnd(jobEndEvent(999, 2100L))

    then:
    stages == [1: 128, 2: 129, 3: 129]
    jobs == [128: [1, 2], 129: [2, 3]]

    when:
    listener.onJobEnd(jobEndEvent(128, 2200L))

    then:
    stages == [2: 129, 3: 129]
    jobs == [129: [2, 3]]

    when:
    listener.onJobEnd(jobEndEvent(129, 2300L))
    listener.onApplicationEnd(applicationEndEvent(2400L))

    then:
    stages.isEmpty()
    jobs.isEmpty()
  }

  def "job end releases stage lookups even without a job span"() {
    setup:
    def listener = getTestDatadogSparkListener()
    def stages = listenerField(listener, "stageToJob")
    stages.putAll([1: 128, 2: 129])
    def jobs = listenerField(listener, "jobToStageIds")
    jobs.putAll([128: [1], 129: [2]])

    when:
    listener.onJobEnd(jobEndEvent(128, 2000L))

    then:
    stages == [2: 129]

    when:
    listener.onJobEnd(jobEndEvent(129, 2100L))

    then:
    stages.isEmpty()
    jobs.isEmpty()
  }

  def "compute available executor time for the whole application"() {
    setup:
    def listener = getTestDatadogSparkListener()

    listener.onApplicationStart(applicationStartEvent(1000L))

    listener.onExecutorAdded(executorAddedEvent(2000L, "executor-1", 4))
    listener.onExecutorAdded(executorAddedEvent(3000L, "executor-2", 5))
    listener.onExecutorRemoved(executorRemovedEvent(4000L, "executor-2"))

    listener.onApplicationEnd(applicationEndEvent(5000L))

    expect:
    def expectedExecutorTime = (5000 - 2000) * 4 + (4000 - 3000) * 5
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          assert span.tags["spark.available_executor_time"] == expectedExecutorTime
        }
      }
    }
  }

  def "compute available executor time for each stage and job"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))

    listener.onExecutorAdded(executorAddedEvent(1100L, "executor-1", 4))
    listener.onJobStart(jobStartEvent(1, 1900L, [1, 2, 3]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 1900L))
    listener.onTaskEnd(taskEndEvent(1, 1900L, 100L, 100L))
    listener.onStageCompleted(stageCompletedEvent(1, 2100L))

    listener.onStageSubmitted(stageSubmittedEvent(2, 2100L))
    listener.onStageSubmitted(stageSubmittedEvent(3, 2100L))

    listener.onTaskEnd(taskEndEvent(2, 2100L, 400L, 0L, 100L))
    listener.onTaskEnd(taskEndEvent(2, 2100L, 500L))
    listener.onTaskEnd(taskEndEvent(3, 2100L, 500L))
    listener.onTaskEnd(taskEndEvent(3, 2100L, 500L))

    listener.onStageCompleted(stageCompletedEvent(2, 2600L))

    listener.onTaskEnd(taskEndEvent(3, 2600L, 400L))
    listener.onTaskEnd(taskEndEvent(3, 2600L, 500L))

    listener.onStageCompleted(stageCompletedEvent(3, 3100L))

    listener.onJobEnd(jobEndEvent(1, 3100L))
    listener.onApplicationEnd(applicationEndEvent(3100L))

    expect:
    /*
     This spark application is composed of one executor of 4 cores available during 2000 units of time.
     The test is generating the following scenario where each character represents 100 units of time
     of a core, that can be executing a task of the corresponding stage id or be idle
     Core1: ........112222233333
     Core2: ..........222223333.
     Core3: ..........33333.....
     Core4: ..........33333.....
     */
    assertTraces(1) {
      trace(5) {
        span {
          operationName "spark.application"
          assert span.tags["spark.available_executor_time"] == 8000L
          assert span.tags["spark.executor_run_time"] == 2900L
          assert span.tags["spark.executor_deserialize_time"] == 100L
          assert span.tags["spark.result_serialization_time"] == 100L
          spanType "spark"
        }
        span {
          operationName "spark.job"
          assert span.tags["spark.available_executor_time"] == 4800L
          assert span.tags["spark.executor_run_time"] == 2900L
          assert span.tags["spark.executor_deserialize_time"] == 100L
          assert span.tags["spark.result_serialization_time"] == 100L
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 3
          assert span.tags["spark.available_executor_time"] == 3000L
          assert span.tags["spark.executor_run_time"] == 1900L
          assert span.tags["spark.executor_deserialize_time"] == 0L
          assert span.tags["spark.result_serialization_time"] == 0L
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 2
          assert span.tags["spark.available_executor_time"] == 1000L
          assert span.tags["spark.executor_run_time"] == 900L
          assert span.tags["spark.executor_deserialize_time"] == 0L
          assert span.tags["spark.result_serialization_time"] == 100L
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 1
          assert span.tags["spark.available_executor_time"] == 800L
          assert span.tags["spark.executor_run_time"] == 100L
          assert span.tags["spark.executor_deserialize_time"] == 100L
          assert span.tags["spark.result_serialization_time"] == 0L
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "compute peak execution memory using the max of all stages"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))

    listener.onJobStart(jobStartEvent(1, 1000L, [1, 2]))

    listener.onStageSubmitted(stageSubmittedEvent(1, 1000L))
    listener.onTaskEnd(taskEndEvent(1, 1000L, 100L, 0L, 0L, 1000L))
    listener.onTaskEnd(taskEndEvent(1, 1000L, 100L, 0L, 0L, 1200L))
    listener.onStageCompleted(stageCompletedEvent(1, 2000L))

    listener.onStageSubmitted(stageSubmittedEvent(2, 2000L))
    listener.onTaskEnd(taskEndEvent(2, 2000L, 100L, 0L, 0L, 1300L))
    listener.onTaskEnd(taskEndEvent(2, 2000L, 100L, 0L, 0L, 1400L))
    listener.onStageCompleted(stageCompletedEvent(2, 3000L))

    listener.onJobEnd(jobEndEvent(1, 3000L))
    listener.onApplicationEnd(applicationEndEvent(3000L))

    expect:
    assertTraces(1) {
      trace(4) {
        span {
          operationName "spark.application"
          assert span.tags["spark.peak_execution_memory"] == 1400L
          spanType "spark"
        }
        span {
          operationName "spark.job"
          assert span.tags["spark.peak_execution_memory"] == 1400L
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 2
          assert span.tags["spark.peak_execution_memory"] == 1400L
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 1
          assert span.tags["spark.peak_execution_memory"] == 1200L
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "feature flag for task histograms"() {
    setup:
    injectSysConfig("spark.task-histogram.enabled", "false")
    def listener = getTestDatadogSparkListener()

    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(1, 1900L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 1900L))
    listener.onTaskEnd(taskEndEvent(1,1900L, 300))
    listener.onStageCompleted(stageCompletedEvent(1, 2200L))
    listener.onJobEnd(jobEndEvent(1, 17200L))
    listener.onApplicationEnd(applicationEndEvent(3100L))

    assertTraces(1) {
      trace(3) {
        span {
          operationName "spark.application"
          spanType "spark"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          assert span.tags["_dd.spark.task_run_time"] == null
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "compute task metrics histograms"() {
    setup:
    def listener = getTestDatadogSparkListener()

    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(1, 1900L, [1, 2]))

    listener.onStageSubmitted(stageSubmittedEvent(1, 1900L))
    for(int i = 1; i <= 100; i++) {
      listener.onTaskEnd(taskEndEvent(1,1900L, 0))
    }
    for(int i = 1; i <= 300; i++) {
      listener.onTaskEnd(taskEndEvent(1,1900L, i))
    }
    listener.onStageCompleted(stageCompletedEvent(1, 2200L))

    listener.onStageSubmitted(stageSubmittedEvent(2, 2200L))
    for(int i = 1; i <= 15000; i++) {
      listener.onTaskEnd(taskEndEvent(2, 2200L, i))
    }

    listener.onStageCompleted(stageCompletedEvent(2, 17200L))
    listener.onJobEnd(jobEndEvent(1, 17200L))
    listener.onApplicationEnd(applicationEndEvent(3100L))

    expect:
    def relativeAccuracy = 1/32D
    assertTraces(1) {
      trace(4) {
        span {
          operationName "spark.application"
          validateRelativeError(span.tags["spark.skew_time"] as double, 7700, relativeAccuracy)
          spanType "spark"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          validateRelativeError(span.tags["spark.skew_time"] as double, 7700, relativeAccuracy)
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 2
          validateRelativeError(span.tags["spark.skew_time"] as double, 7500, relativeAccuracy)
          validateSerializedHistogram(span.tags["_dd.spark.task_run_time"] as String, 7500, 11250, 15000, relativeAccuracy)
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          assert span.tags["stage_id"] == 1
          validateRelativeError(span.tags["spark.skew_time"] as double, 200, relativeAccuracy)
          validateSerializedHistogram(span.tags["_dd.spark.task_run_time"] as String, 100, 200, 300, relativeAccuracy)
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "sets up OpenLineage trace id properly"() {
    setup:
    def conf = new SparkConf()
    conf.set("spark.openlineage.parentRunId", "ad3b6baa-8d88-3b38-8dbe-f06232249a84")
    conf.set("spark.openlineage.parentJobNamespace", "default")
    conf.set("spark.openlineage.parentJobName", "dag-push-to-s3-spark.upload_to_s3")
    conf.set("spark.openlineage.rootParentRunId", "01964820-5280-7674-b04e-82fbed085f39")
    conf.set("spark.openlineage.rootParentJobNamespace", "default")
    conf.set("spark.openlineage.rootParentJobName", "dag-push-to-s3-spark")
    def listener = getTestDatadogSparkListener(conf)

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          assert span.context.traceId.toString() == "13959090542865903119"
        }
      }
    }
  }

  def "EMR Serverless application uses the shared external span links mode"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, Boolean.toString(linksEnabled))
    injectEnvConfig("SERVERLESS_EMR_CUSTOMER_ACCOUNT_ID", "149007321863", false)
    injectEnvConfig("AWS_REGION", "us-east-1", false)
    injectEnvConfig("SERVERLESS_EMR_VIRTUAL_CLUSTER_ID", "00gaq94g4eo5rc09", false)
    injectEnvConfig("SERVERLESS_EMR_JOB_ID", "00gaq97sidsnb00b", false)
    injectEnvConfig("SERVERLESS_EMR_ATTEMPT_ID", attempt, false)

    def conf = new SparkConf()
    conf.set("spark.master", "custom:emr-serverless")
    conf.set("spark.app.id", "00gaq97sidsnb00b")
    if (olMode != "none") {
      conf.set("spark.openlineage.parentRunId", "ad3b6baa-8d88-3b38-8dbe-f06232249a84")
      conf.set("spark.openlineage.parentJobNamespace", "default")
      conf.set("spark.openlineage.parentJobName", "dag-push-to-s3-spark.upload_to_s3")
      conf.set("spark.openlineage.rootParentRunId", "01964820-5280-7674-b04e-82fbed085f39")
      conf.set("spark.openlineage.rootParentJobNamespace", "default")
      conf.set("spark.openlineage.rootParentJobName", "dag-push-to-s3-spark")
    }
    if (olMode == "invalid") {
      conf.set("spark.openlineage.parentRunId", "invalid-uuid")
    } else if (olMode == "incomplete") {
      conf.remove("spark.openlineage.rootParentJobName")
    }
    def awsTraceId = DDTraceId.from(attempt == "1" ? "17919456064514562730" : "5422150067919313179")
    def awsSpanId = Long.parseUnsignedLong(attempt == "1" ? "11179190246913320213" : "7962063396778930899")
    def hasOlParent = olMode == "valid"
    def listener = getTestDatadogSparkListener(conf)
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    def forwardedTraceId = listener.getTraceIdForOpenLineage()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    def olTags = listener.openLineageSparkConf.get("spark.openlineage.run.tags").split(";")
    listener.onJobStart(jobStartEvent(1, 1200L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 1300L))
    listener.onStageCompleted(stageCompletedEvent(1, 1800L))
    listener.onJobEnd(jobEndEvent(1, 1900L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(3) {
        sortSpansByStart()
        span {
          operationName "spark.application"
          spanType "spark"
          if (linksEnabled) {
            parent()
            assert span.context.traceId != awsTraceId
            assert span.context.traceId.toString() != "13959090542865903119"
          } else if (hasOlParent) {
            assert span.context.traceId.toString() == "13959090542865903119"
            assert span.parentId == 2903780135964948649L
          } else {
            parent()
            assert span.context.traceId != awsTraceId
          }
          if (linksEnabled) {
            links({
              if (hasOlParent) {
                link(DDTraceId.from("13959090542865903119"), 2903780135964948649L, SAMPLED_FLAG)
              }
              link(awsTraceId, awsSpanId)
            })
            assert span.tags["emr_serverless.account_id"] == "149007321863"
            assert span.tags["emr_serverless.region"] == "us-east-1"
            assert span.tags["emr_serverless.application_id"] == "00gaq94g4eo5rc09"
            assert span.tags["emr_serverless.job_run_id"] == "00gaq97sidsnb00b"
            assert span.tags["emr_serverless.attempt"] == attempt
          } else {
            assert span.links.empty
            assert !span.tags.containsKey("emr_serverless.job_run_id")
          }
          assert forwardedTraceId == span.context.traceId
          assert olTags.contains("_dd.trace_id:" + span.context.traceId.toString())
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(1))
        }
      }
    }

    where:
    linksEnabled | olMode       | attempt
    false        | "none"       | "1"
    false        | "valid"      | "1"
    false        | "invalid"    | "1"
    false        | "none"       | "2"
    false        | "valid"      | "2"
    false        | "invalid"    | "2"
    true         | "none"       | "1"
    true         | "valid"      | "1"
    true         | "invalid"    | "1"
    true         | "incomplete" | "1"
    true         | "none"       | "2"
    true         | "valid"      | "2"
    true         | "invalid"    | "2"
    true         | "incomplete" | "2"
  }

  def "retains ordinary Spark context when EMR Serverless identity is unavailable"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, Boolean.toString(linksEnabled))
    injectEnvConfig("SERVERLESS_EMR_CUSTOMER_ACCOUNT_ID", "149007321863", false)
    injectEnvConfig("AWS_REGION", "us-east-1", false)
    injectEnvConfig("SERVERLESS_EMR_VIRTUAL_CLUSTER_ID", "00gaq94g4eo5rc09", false)
    injectEnvConfig("SERVERLESS_EMR_JOB_ID", "00gaq97sidsnb00b", false)
    if (attempt == null) {
      removeEnvConfig("SERVERLESS_EMR_ATTEMPT_ID", false)
    } else {
      injectEnvConfig("SERVERLESS_EMR_ATTEMPT_ID", attempt, false)
    }
    def conf = new SparkConf()
    conf.set("spark.master", master)
    conf.set("spark.app.id", "00gaq97sidsnb00b")
    def listener = getTestDatadogSparkListener(conf)
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    def olTags = listener.openLineageSparkConf.get("spark.openlineage.run.tags").split(";")
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert span.context.traceId.toString() != "17919456064514562730"
          assert span.links.empty
          assert !span.tags.containsKey("emr_serverless.job_run_id")
          assert olTags.contains("_dd.trace_id:" + span.context.traceId.toString())
        }
      }
    }

    where:
    master                  | attempt | linksEnabled
    "custom:emr-serverless" | null    | false
    "custom:emr-serverless" | "01"    | false
    "yarn"                  | "1"     | false
    "custom:emr-serverless" | null    | true
    "custom:emr-serverless" | "01"    | true
    "yarn"                  | "1"     | true
  }

  def "span links mode creates an independent application trace linked to OpenLineage"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true")
    def conf = new SparkConf()
    conf.set("spark.openlineage.parentRunId", "ad3b6baa-8d88-3b38-8dbe-f06232249a84")
    conf.set("spark.openlineage.parentJobNamespace", "default")
    conf.set("spark.openlineage.parentJobName", "dag-push-to-s3-spark.upload_to_s3")
    conf.set("spark.openlineage.rootParentRunId", "01964820-5280-7674-b04e-82fbed085f39")
    conf.set("spark.openlineage.rootParentJobNamespace", "default")
    conf.set("spark.openlineage.rootParentJobName", "dag-push-to-s3-spark")
    def externalContext = OpenlineageParentContext.from(conf).get()
    def listener = getTestDatadogSparkListener(conf)
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert span.context.traceId != externalContext.traceId
          links({
            link(externalContext.traceId, externalContext.spanId, SAMPLED_FLAG)
          })
          assert span.tags["openlineage_parent_run_id"] == externalContext.parentRunId
          assert listener.openLineageSparkConf
          .get("spark.openlineage.run.tags")
          .split(";")
          .contains("_dd.trace_id:" + span.context.traceId)
        }
      }
    }
  }

  def "span links mode ignores incomplete OpenLineage link metadata"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true")
    def conf = new SparkConf()
      .set("spark.openlineage.parentRunId", "ad3b6baa-8d88-3b38-8dbe-f06232249a84")
      .set("spark.openlineage.parentJobNamespace", "default")
      .set("spark.openlineage.parentJobName", "parent")
      .set("spark.openlineage.rootParentRunId", "01964820-5280-7674-b04e-82fbed085f39")
      .set("spark.openlineage.rootParentJobName", "root")
    def listener = getTestDatadogSparkListener(conf)

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert !span.tags.containsKey(DDTags.SPAN_LINKS)
        }
      }
    }
  }

  def "span links mode ignores an ambient active span"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true")
    def listener = getTestDatadogSparkListener()

    when:
    runUnderTrace("ambient") {
      listener.onApplicationStart(applicationStartEvent(1000L))
      listener.onApplicationEnd(applicationEndEvent(2000L))
    }

    then:
    assertTraces(2, SORT_TRACES_BY_NAMES) {
      trace(1) {
        span {
          operationName "ambient"
          parent()
        }
      }
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
        }
      }
    }
  }

  def "span links mode preserves callback-driven descendant finalization"() {
    setup:
    injectSysConfig(DATA_JOBS_SPARK_SPAN_LINKS_ENABLED, "true")
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(1, 1200L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 1300L))

    when:
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    TEST_WRITER.empty

    when:
    listener.onStageCompleted(stageCompletedEvent(1, 2200L))
    listener.onJobEnd(jobEndEvent(1, 2300L))

    then:
    assertTraces(1) {
      trace(3) {
        sortSpansByStart()
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "test lastJobFailed is not set when job is cancelled"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onJobStart(jobStartEvent(1, 1900L, [1]))
    listener.onJobEnd(jobFailedEvent(1, 2200L, "Job was cancelled by user"))
    listener.onApplicationEnd(applicationEndEvent(2300L))

    expect:
    assertTraces(1) {
      trace(2) {
        span {
          operationName "spark.application"
          resourceName "spark.application"
          spanType "spark"
          errored false
          parent()
        }
        span {
          operationName "spark.job"
          spanType "spark"
          errored true
          childOf(span(0))
        }
      }
    }
  }

  def "YARN cluster application waits for exit code #exitCode after Spark stops"() {
    setup:
    def conf = new SparkConf(false)
      .set("spark.master", "yarn")
      .set("spark.submit.deployMode", "cluster")
    def listener = getTestDatadogSparkListener(conf)
    listener.onApplicationStart(applicationStartEvent(1000L))

    when:
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    TEST_WRITER.empty

    when:
    listener.finishApplication(3000L, null, exitCode, message)

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored (exitCode != 0)
          parent()
          if (exitCode != 0) {
            assert span.tags["error.type"] == "Spark Application Failed with exit code " + exitCode
            assert span.tags["error.message"] == message
          }
        }
      }
    }

    cleanup:
    listener.finishApplication(3000L, null, exitCode, message)

    where:
    exitCode | message
    1        | "User application exited with status 1"
    0        | null
  }

  def "application end still finishes spans for #master in #deployMode mode"() {
    setup:
    def conf = new SparkConf(false)
      .set("spark.master", master)
      .set("spark.submit.deployMode", deployMode)
    def listener = getTestDatadogSparkListener(conf)
    listener.onApplicationStart(applicationStartEvent(1000L))

    when:
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored false
          parent()
        }
      }
    }

    where:
    master  | deployMode
    "yarn"  | "client"
    "local" | "client"
    "local" | "cluster"
  }

  def "test SQL analysis failure marks application span as error"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))

    // Simulate a SQL failure during Catalyst analysis (before any Spark job is submitted)
    def analysisException = new RuntimeException("[TABLE_OR_VIEW_NOT_FOUND] The table or view `missing_table` cannot be found.")
    listener.onSqlFailure(analysisException)

    listener.onApplicationEnd(applicationEndEvent(2000L))

    expect:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored true
          parent()
          assert span.tags["error.type"] == "Spark SQL Failed"
          assert span.tags["error.message"] == "[TABLE_OR_VIEW_NOT_FOUND] The table or view `missing_table` cannot be found."
          assert span.tags["error.stack"] != null
        }
      }
    }
  }

  def "test SQL analysis failure after application end is ignored"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    when:
    listener.onSqlFailure(new RuntimeException("late SQL error"))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored false
          parent()
        }
      }
    }
  }

  def "test SQL analysis failure does not override job failure"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))

    // SQL failure happens first
    listener.onSqlFailure(new RuntimeException("SQL error"))

    // Then a job runs and fails — job failure should take precedence
    listener.onJobStart(jobStartEvent(1, 1500L, [1]))
    listener.onStageSubmitted(stageSubmittedEvent(1, 1500L))
    listener.onStageCompleted(stageCompletedEvent(1, 1800L))
    listener.onJobEnd(jobFailedEvent(1, 2000L, "Job aborted due to NullPointerException"))

    listener.onApplicationEnd(applicationEndEvent(3000L))

    expect:
    assertTraces(1) {
      trace(3) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored true
          parent()
          // Job failure should take precedence over SQL failure
          assert span.tags["error.type"] == "Spark Application Failed"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          errored true
          childOf(span(0))
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(1))
        }
      }
    }
  }

  def "test setupOpenLineage gets service name"(boolean serviceNameSetByUser, String serviceName, String sparkAppName) {
    setup:
    SparkConf sparkConf = new SparkConf()
    injectSysConfig("dd.service.name.set.by.user", Boolean.toString(serviceNameSetByUser))
    if (serviceNameSetByUser) {
      injectSysConfig("dd.service.name", serviceName)
    }
    if (sparkAppName != null) {
      sparkConf.set("spark.app.name", sparkAppName)
    }

    def listener = getTestDatadogSparkListener(sparkConf)
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    listener.setupOpenLineage(Mock(DDTraceId))

    expect:
    assert listener
    .openLineageSparkConf
    .get("spark.openlineage.run.tags")
    .split(";")
    .contains("_dd.ol_service:expected-service-name")

    where:
    serviceNameSetByUser | serviceName             | sparkAppName
    true                 | "expected-service-name" | null
    false                | null                    | "expected-service-name"
    true                 | "spark"                 | "expected-service-name"
    true                 | "hadoop"                | "expected-service-name"
  }

  def "test setupOpenLineage gets service name on databricks environment"() {
    setup:
    SparkConf sparkConf = new SparkConf()
    sparkConf.set("spark.databricks.sparkContextId", "some-context")
    sparkConf.set("spark.databricks.clusterUsageTags.clusterAllTags", "[{\"key\":\"RunName\",\"value\":\"some-run-name\"}]")


    def listener = getTestDatadogSparkListener(sparkConf)
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    listener.setupOpenLineage(Mock(DDTraceId))

    expect:
    assert listener
    .openLineageSparkConf
    .get("spark.openlineage.run.tags")
    .split(";")
    .contains("_dd.ol_service:databricks.job-cluster.some-run-name")
  }

  def "test setupOpenLineage fills ProcessTags"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    listener.setupOpenLineage(Mock(DDTraceId))

    expect:
    assert listener
    .openLineageSparkConf
    .get("spark.openlineage.run.tags")
    .split(";")
    .contains("_dd.ol_intake.process_tags:" + ProcessTags.getTagsForSerialization())
  }

  def "test DD_TAGS are put into a single attributes of application span"() {
    setup:
    def ddTags = "tagKey1:tagKeyValue1,tagKey2:tagKeyValue2"
    injectSysConfig("dd.tags", ddTags)
    def listener = getTestDatadogSparkListener()
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(5000L))

    expect:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          assert span.tags["djm.tags"] == ddTags
        }
      }
    }
  }

  def "test setupOpenLineage fills circuit breaker config"(
    Boolean configEnabled,
    String sparkConfCircuitBreakerType,
    String expectedCircuitBreakerType
  ) {
    setup:
    injectSysConfig("data.jobs.openlineage.timeout.enabled", configEnabled.toString())
    def listener = getTestDatadogSparkListener()
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    if (sparkConfCircuitBreakerType != null) {
      listener.openLineageSparkConf.set("spark.openlineage.circuitBreaker.type", sparkConfCircuitBreakerType)
    }
    listener.setupOpenLineage(Mock(DDTraceId))

    expect:
    assert listener
    .openLineageSparkConf
    .getOption("spark.openlineage.circuitBreaker.type") == Option.apply(expectedCircuitBreakerType)
    assert listener
    .openLineageSparkConf
    .getOption("spark.openlineage.circuitBreaker.timeoutInSeconds") == ((expectedCircuitBreakerType == "timeout") ? Option.apply("60") : Option.apply(null))

    where:
    configEnabled | sparkConfCircuitBreakerType  | expectedCircuitBreakerType
    true          | null                         | "timeout"
    true          | "other"                      | "other"
    false         | null                         | null
  }

  def "test OpenLineage's circuit breaker timeout can be overriden"() {
    setup:
    def listener = getTestDatadogSparkListener()
    listener.openLineageSparkListener = Mock(SparkListenerInterface)
    listener.openLineageSparkConf = new SparkConf()
    listener.openLineageSparkConf.set("spark.openlineage.circuitBreaker.timeoutInSeconds", "120")
    listener.setupOpenLineage(Mock(DDTraceId))

    expect:
    assert listener
    .openLineageSparkConf
    .getOption("spark.openlineage.circuitBreaker.timeoutInSeconds") == Option.apply("120")
  }

  def "sets spark.openlineage.appName tag when configured"() {
    setup:
    def conf = new SparkConf()
    conf.set("spark.openlineage.appName", "my-ol-app-name")
    def listener = getTestDatadogSparkListener(conf)

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          assert span.tags["spark.openlineage.appName"] == "my-ol-app-name"
        }
      }
    }
  }

  def "does not set spark.openlineage.appName tag when not configured"() {
    setup:
    def listener = getTestDatadogSparkListener()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onApplicationEnd(applicationEndEvent(2000L))

    then:
    assertTraces(1) {
      trace(1) {
        span {
          operationName "spark.application"
          spanType "spark"
          assert !span.tags.containsKey("spark.openlineage.appName")
        }
      }
    }
  }

  protected validateRelativeError(double value, double expected, double relativeAccuracy) {
    double relativeError = Math.abs(value - expected) / expected
    assert relativeError < relativeAccuracy
  }

  protected validateSerializedHistogram(String base64Hist, double expectedP50, double expectedP75, double expectedMax, double relativeAccuracy) {
    byte[] bytes = Base64.getDecoder().decode(base64Hist)

    def sketch = DDSketchProtoBinding.fromProto({
      new CollapsingLowestDenseStore(512)
    }, DDSketch.parseFrom(bytes))

    validateRelativeError(sketch.getValueAtQuantile(0.5), expectedP50, relativeAccuracy)
    validateRelativeError(sketch.getValueAtQuantile(0.75), expectedP75, relativeAccuracy)
    validateRelativeError(sketch.getMaxValue(), expectedMax, relativeAccuracy)
  }
}
