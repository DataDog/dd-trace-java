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
    def lastSqlFailedField = AbstractDatadogSparkListener.getDeclaredField("lastSqlFailed")
    lastSqlFailedField.setAccessible(true)

    when:
    listener.onSqlFailure(new RuntimeException("late SQL error"))

    then:
    !lastSqlFailedField.getBoolean(listener)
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

  protected connectSessionStartedEvent(String sessionId, String userId, long time) {
    new org.apache.spark.sql.connect.service.SparkListenerConnectSessionStarted(sessionId, userId, time)
  }

  protected connectSessionClosedEvent(String sessionId, String userId, long time) {
    new org.apache.spark.sql.connect.service.SparkListenerConnectSessionClosed(sessionId, userId, time)
  }

  // A job run by a Spark Connect session: Spark Connect puts the operation tag in spark.job.tags,
  // next to any tags the client added with SparkSession.addTag.
  protected connectJobStartEvent(Integer jobId, Long time, String userId, String sessionId, Map<String, String> extraProperties = [:]) {
    def properties = new Properties()
    properties.setProperty(
      "spark.job.tags",
      "client_tag,SparkConnect_OperationTag_User_${userId}_Session_${sessionId}_Operation_op-${jobId}".toString())
    extraProperties.each { k, v -> properties.setProperty(k, v) }

    return new SparkListenerJobStart(
      jobId,
      time,
      JavaConverters.asScalaBuffer([]).toSeq(),
      properties
      )
  }

  def "spark connect: one application trace per session, from session start to session close"() {
    setup:
    def listener = getTestDatadogSparkListener()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-a", "alice", 2000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-b", "bob", 2100L))
    // A session that never runs a job produces no trace.
    listener.onOtherEvent(connectSessionStartedEvent("session-idle", "carol", 2200L))

    // Session A runs two queries: model_name is set for the whole session, query_id per query.
    listener.onJobStart(connectJobStartEvent(1, 3000L, "alice", "session-a", ["spark.datadog.tags.model_name": "model_a", "spark.datadog.tags.query_id": "q1"]))
    listener.onJobStart(connectJobStartEvent(2, 3100L, "bob", "session-b"))
    listener.onJobEnd(jobEndEvent(1, 3500L))
    listener.onJobStart(connectJobStartEvent(3, 3600L, "alice", "session-a", ["spark.datadog.tags.model_name": "model_a", "spark.datadog.tags.query_id": "q2"]))
    listener.onJobEnd(jobEndEvent(3, 4000L))
    listener.onJobEnd(jobFailedEvent(2, 4100L, "some failure"))

    listener.onOtherEvent(connectSessionClosedEvent("session-a", "alice", 5000L))
    listener.onOtherEvent(connectSessionClosedEvent("session-b", "bob", 6000L))
    listener.onOtherEvent(connectSessionClosedEvent("session-idle", "carol", 6500L))
    listener.onApplicationEnd(applicationEndEvent(9000L))

    then:
    // No server-wide application trace: every job belonged to a session.
    assertTraces(2, SORT_TRACES_BY_START) {
      trace(3) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored false
          parent()
          assert span.startTime == 2000L * 1000 * 1000
          assert span.durationNano == 3000L * 1000 * 1000
          assert span.tags["spark_connect.session_id"] == "session-a"
          assert span.tags["spark_user"] == "alice"
          assert span.tags["model_name"] == "model_a"
          assert !span.tags.containsKey("query_id")
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
          assert span.tags["job_id"] == 3
          assert span.tags["query_id"] == "q2"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
          assert span.tags["job_id"] == 1
          assert span.tags["query_id"] == "q1"
        }
      }
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          errored true
          parent()
          assert span.startTime == 2100L * 1000 * 1000
          assert span.durationNano == 3900L * 1000 * 1000
          assert span.tags["spark_connect.session_id"] == "session-b"
          assert span.tags["spark_user"] == "bob"
          assert span.tags["error.type"] == "Spark Application Failed"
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

  def "spark connect: sessions still open when the server stops end with it"() {
    setup:
    def listener = getTestDatadogSparkListener()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-a", "alice", 2000L))
    listener.onJobStart(connectJobStartEvent(1, 3000L, "alice", "session-a"))
    listener.onJobEnd(jobEndEvent(1, 4000L))
    listener.onApplicationEnd(applicationEndEvent(9000L))

    then:
    assertTraces(1) {
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert span.startTime == 2000L * 1000 * 1000
          assert span.durationNano == 7000L * 1000 * 1000
          assert span.tags["spark_connect.session_id"] == "session-a"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
      }
    }
  }

  def "spark connect: jobs outside any session use the global application span"() {
    setup:
    def listener = getTestDatadogSparkListener()

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-a", "alice", 2000L))
    listener.onJobStart(connectJobStartEvent(1, 3000L, "alice", "session-a"))
    listener.onJobEnd(jobEndEvent(1, 4000L))
    listener.onOtherEvent(connectSessionClosedEvent("session-a", "alice", 5000L))
    listener.onJobStart(jobStartEvent(2, 6000L, []))
    listener.onJobEnd(jobEndEvent(2, 7000L))
    listener.onApplicationEnd(applicationEndEvent(9000L))

    then:
    assertTraces(2, SORT_TRACES_BY_START) {
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert !span.tags.containsKey("spark_connect.session_id")
          assert span.tags["application_name"] == "some_app_name"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          assert span.tags["job_id"] == 2
          childOf(span(0))
        }
      }
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert span.tags["spark_connect.session_id"] == "session-a"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          assert span.tags["job_id"] == 1
          childOf(span(0))
        }
      }
    }
  }

  def "spark connect: a session joins the OpenLineage parent trace set in its own settings"() {
    setup:
    def listener = getTestDatadogSparkListener()
    def olParent = [
      "spark.openlineage.parentRunId": "ad3b6baa-8d88-3b38-8dbe-f06232249a84",
      "spark.openlineage.parentJobNamespace": "default",
      "spark.openlineage.parentJobName": "dag-push-to-s3-spark.upload_to_s3",
      "spark.openlineage.rootParentRunId": "01964820-5280-7674-b04e-82fbed085f39",
      "spark.openlineage.rootParentJobNamespace": "default",
      "spark.openlineage.rootParentJobName": "dag-push-to-s3-spark",
    ]

    when:
    listener.onApplicationStart(applicationStartEvent(1000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-a", "alice", 2000L))
    listener.onOtherEvent(connectSessionStartedEvent("session-b", "bob", 2100L))
    listener.onJobStart(connectJobStartEvent(1, 3000L, "alice", "session-a", olParent))
    listener.onJobEnd(jobEndEvent(1, 3500L))
    listener.onJobStart(connectJobStartEvent(2, 3600L, "bob", "session-b"))
    listener.onJobEnd(jobEndEvent(2, 4000L))
    listener.onOtherEvent(connectSessionClosedEvent("session-a", "alice", 5000L))
    listener.onOtherEvent(connectSessionClosedEvent("session-b", "bob", 6000L))
    listener.onApplicationEnd(applicationEndEvent(9000L))

    then:
    assertTraces(2, SORT_TRACES_BY_START) {
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          // The same trace id the batch test above derives from the root parent run id.
          assert span.context.traceId.toString() == "13959090542865903119"
          assert span.tags["spark_connect.session_id"] == "session-a"
          assert span.tags["openlineage_parent_run_id"] == "ad3b6baa-8d88-3b38-8dbe-f06232249a84"
          assert span.tags["openlineage_root_parent_job_name"] == "dag-push-to-s3-spark"
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
      }
      trace(2) {
        span {
          operationName "spark.application"
          spanType "spark"
          parent()
          assert span.context.traceId.toString() != "13959090542865903119"
          assert span.tags["spark_connect.session_id"] == "session-b"
          assert !span.tags.containsKey("openlineage_parent_run_id")
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(0))
        }
      }
    }
  }

  def "spark connect: session id is read from the operation tag in spark.job.tags"() {
    expect:
    def properties = new Properties()
    if (jobTags != null) {
      properties.setProperty("spark.job.tags", jobTags)
    }
    AbstractDatadogSparkListener.getSparkConnectSessionId(properties) == sessionId

    where:
    jobTags                                                                  | sessionId
    "SparkConnect_OperationTag_User_alice_Session_abc-123_Operation_op-1"   | "abc-123"
    "tag1,SparkConnect_OperationTag_User_a_b_Session_s1_Operation_o1,tag2"  | "s1"
    "tag1,tag2"                                                              | null
    "SparkConnect_OperationTag_User_alice_Session__Operation_op-1"          | null
    null                                                                     | null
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
