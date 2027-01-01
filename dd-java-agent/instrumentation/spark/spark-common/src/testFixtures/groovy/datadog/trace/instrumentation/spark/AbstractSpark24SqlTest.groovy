package datadog.trace.instrumentation.spark

import com.fasterxml.jackson.databind.ObjectMapper
import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.asserts.TraceAssert
import groovy.json.JsonSlurper
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.Row
import org.apache.spark.sql.RowFactory
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.types.StructType

abstract class AbstractSpark24SqlTest extends InstrumentationSpecification {

  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig("dd.integration.spark.enabled", "true")
    injectSysConfig("dd.integration.openlineage-spark.enabled", "true")
    injectSysConfig("dd.data.jobs.experimental_features.enabled", "true")
  }

  static Dataset<Row> generateSampleDataframe(SparkSession spark) {
    def structType = new StructType()
    structType = structType.add("string_col", "String", false)
    structType = structType.add("double_col", "Double", false)

    def rows = new ArrayList<Row>()
    rows.add(RowFactory.create("first", 1.2d))
    rows.add(RowFactory.create("first", 1.3d))
    rows.add(RowFactory.create("second", 1.6d))
    spark.createDataFrame(rows, structType)
  }

  static assertStringSQLPlanIn(ArrayList<String> expectedStrings, String actualString, String name) {
    def jsonSlurper = new JsonSlurper()
    def actual = jsonSlurper.parseText(normalizeColumnRefs(actualString))

    for (String expectedString : expectedStrings) {
      try {
        def expected = jsonSlurper.parseText(normalizeColumnRefs(expectedString))
        assertSQLPlanEquals(expected, actual, name)
        return
      } catch (AssertionError e) {
        System.err.println("Failed to assert $expectedString, attempting next")
      }
    }

    throw new AssertionError("No matching SQL Plan found for $actualString in $expectedStrings")
  }

  static assertStringSQLPlanEquals(String expectedString, String actualString, String name) {
    def jsonSlurper = new JsonSlurper()

    def expected = jsonSlurper.parseText(normalizeColumnRefs(expectedString))
    def actual = jsonSlurper.parseText(normalizeColumnRefs(actualString))

    assertSQLPlanEquals(expected, actual, name)
  }

  // Similar to assertStringSQLPlanEquals, but the actual plan can be a subset of the expected plan
  // This is used for spark 2.4 where the exact SQL plan is not deterministic
  protected static assertStringSQLPlanSubset(String expectedString, String actualString, String name) {
    def jsonSlurper = new JsonSlurper()

    def expected = jsonSlurper.parseText(normalizeColumnRefs(expectedString))
    def actual = jsonSlurper.parseText(normalizeColumnRefs(actualString))

    try {
      assertSQLPlanEquals(expected.children[0], actual, name)
      return // If is a subset, the test is successful
    }
    catch (AssertionError e) {
      System.err.println("Failed to assert $expectedString, attempting parent")
    }

    assertSQLPlanEquals(expected, actual, name)
  }

  private static assertSQLPlanEquals(Object expected, Object actual, String name) {
    assert expected.node == actual.node
    assert expected.keySet() == actual.keySet()

    def prefix = "$name on $expected.node node:\n\t"

    // Checking all keys except children, meta, and metrics that are checked after
    expected.keySet().each { key ->
      if (!['children', 'metrics', 'meta'].contains(key)) {
        if (expected[key] != "any") {
          // Some metric values will varies between runs
          // In the case, setting the expected value to "any" skips the assertion
          assert expected[key] == actual[key]: prefix + "value of \"$key\" does not match $expected.key, got $actual.key"
        }
      }
    }

    // Checking the meta values are the same on both sides
    if (expected.meta == null) {
      assert actual.meta == null
    } else {
      try {
        def expectedMeta = expected.meta
        def actualMeta = actual.meta

        assert actualMeta.size() == expectedMeta.size() : prefix + "meta size of $expectedMeta does not match $actualMeta"

        def numKnownKeys = 0
        actual.meta.each { actualMetaKey, actualMetaValue ->
          if (expectedMeta.containsKey(actualMetaKey)) {
            numKnownKeys += 1
          } else if (!actualMetaKey.startsWith("_dd.unknown_key.")) {
            throw new AssertionError(prefix + "unexpected key \"$actualMetaKey\" found, not valid unknown key with prefix '_dd.unknown_key.' or in $expectedMeta")
          }
        }

        // Assume unknown keys are all or nothing (a single known key means we must compare keys)
        if (numKnownKeys == actual.meta.size()) {
          expected.meta.each { expectedMetaKey, expectedMetaValue ->
            if (actualMeta.containsKey(expectedMetaKey)) {
              def actualMetaValue = actualMeta[expectedMetaKey]
              if (expectedMetaValue instanceof List) {
                assert expectedMetaValue ==~ actualMetaValue : prefix + "value of meta key \"$expectedMetaKey\" does not match \"$expectedMetaValue\", got \"$actualMetaValue\""
              } else {
                // Don't assert meta values where expectation is "any"
                assert expectedMetaValue == "any" || expectedMetaValue == actualMetaValue: prefix + "value of meta key \"$expectedMetaKey\" does not match \"$expectedMetaValue\", got \"$actualMetaValue\""
              }
            } else {
              // Defensive, should never happen
              assert actualMeta.containsKey(expectedMetaKey) : prefix + "meta key \"$expectedMetaKey\" not found in $actualMeta"
            }
          }
        } else {
          def expectedValuesList = getMetaValues(expectedMeta)
          def actualValuesList = getMetaValues(actualMeta)

          // We filter out items marked as "any" in `expectedValuesList`, so check that subset of expected values exists
          // in the actual list returned. Note this could mean a value that was designated for "any" is used to validate
          // another key's value incorrectly:
          //    e.g. actual={a:b, c:d}, expected={a:any, c:b}
          assert actualValuesList.containsAll(expectedValuesList) : prefix + "expected values not contained in actual, expected $expectedValuesList, got $actualValuesList"
        }
      } catch (AssertionError e) {
        generateMetaExpectations(actual, name)
        throw e
      }
    }

    // Checking the metrics are the same on both side
    if (expected.metrics == null) {
      assert actual.metrics == null
    } else {
      expected.metrics.sort { it.keySet() }
      actual.metrics.sort { it.keySet() }

      [expected.metrics, actual.metrics].transpose().each { metricPair ->
        def expectedMetric = metricPair[0]
        def actualMetric = metricPair[1]

        assert expectedMetric.size() == actualMetric.size(): prefix + "metric size of $expectedMetric does not match $actualMetric"

        // Each metric is a dict { "metric_name": "metric_value", "type": "metric_type", "sum": "metric_sum" }
        expectedMetric.each { key, expectedValue ->
          assert actualMetric.containsKey(key): prefix + "metric key \"$key\" not found in $actualMetric. \n\tactual: $actual.metrics, \n\texpected: $expected.metrics"

          // Some metric values are duration that will varies between runs
          // In the case, setting the expected value to "any" skips the assertion
          def actualValue = actualMetric[key]
          assert expectedValue == "any" || actualValue == expectedValue: prefix + "value of metric key \"$key\" does not match \"$expectedValue\", got $actualValue. \n\tactual: $actual.metrics, \n\texpected: $expected.metrics"
        }
      }
    }

    // Recursively check that the children are the same on both side
    if (expected.children == null) {
      assert actual.children == null
    } else {
      expected.children.sort { it.node }
      actual.children.sort { it.node }

      [expected.children, actual.children].transpose().each { childPair ->
        assertSQLPlanEquals(childPair[0], childPair[1], name)
      }
    }
  }

  static List getMetaValues(Map obj) {
    List res = new ArrayList()
    obj.values().forEach { val ->
      if (val == "any") {
        // skip
      } else if (val instanceof Map) {
        res.add(getMetaValues(val))
      } else {
        res.add(val)
      }
    }
    // sort to keep nested values stable
    return res.sort()
  }

  // Expression IDs are process-global and depend on which query ran first.
  protected static Object normalizeColumnRefs(Object plan) {
    if (plan instanceof String) {
      return plan.replaceAll(/#\d+L?/, '#N').replaceAll(/plan_id=\d+/, 'plan_id=N')
    } else if (plan instanceof List) {
      return plan.collect { normalizeColumnRefs(it) }
    } else if (plan instanceof Map) {
      return plan.collectEntries { k, v -> [k, normalizeColumnRefs(v)] }
    }
    return plan
  }

  static String escapeJsonString(String source) {
    for (char c : """{}"[]()""".toCharArray()) {
      source = source.replace(c.toString(), "\\" + c.toString())
    }
    return source
  }

  private static generateMetaExpectations(Object actual, String name) {
    ObjectMapper mapper = new ObjectMapper()

    def simpleString = actual["nodeDetailString"]
    def child = "N/A"
    def values = [:]

    actual["meta"].each { key, value ->
      if (key == "_dd.unparsed") {
        values.put("_dd.unparsed", "any")
        child = value
      } else {
        values.put(key, value)
      }
    }
    def prettyValues = "\n\"meta\": " + mapper.writerWithDefaultPrettyPrinter().writeValueAsString(values.sort { it -> it.key }) + ","
    System.err.println("$actual.node\n\tname=$name\n\tchild=$child\n\tvalues=$prettyValues\n\tsimpleString=$simpleString")
  }

  def "preserve SQL stage lineage when reusing a grouped Dataset shuffle"() {
    def sparkSession = SparkSession.builder()
      .config("spark.master", "local[2]")
      .config("spark.sql.shuffle.partitions", "2")
      .getOrCreate()

    def grouped = generateSampleDataframe(sparkSession).groupBy("string_col").avg("double_col")
    def firstResult
    def secondResult
    try {
      firstResult = grouped.collectAsList()
      // Process SQLExecutionEnd before the next execution reuses the completed shuffle.
      sparkSession.sparkContext().listenerBus().waitUntilEmpty(10000)
      secondResult = grouped.collectAsList()
    } finally {
      sparkSession.stop()
    }

    expect:
    firstResult.collectEntries { [(it.getString(0)): it.getDouble(1)] } == [first: 1.25d, second: 1.6d]
    secondResult.toSet() == firstResult.toSet()
    assertTraces(1) {
      trace(8) {
        assertReusedShuffleTrace(it)
      }
    }
  }

  static void assertReusedShuffleTrace(TraceAssert traceAssert) {
    def spans = (0..<8).collect { traceAssert.span(it) }
    def application = spans.find { it.spanName.toString() == "spark.application" }
    def sqlSpans = spans.findAll { it.spanName.toString() == "spark.sql" }
    def jobs = spans.findAll { it.spanName.toString() == "spark.job" }
    def stages = spans.findAll { it.spanName.toString() == "spark.stage" }
    assert application != null
    assert sqlSpans.size() == 2
    assert jobs.size() == 2
    assert stages.size() == 3

    def producer = stages.find { it.tags["parent_stage_ids"] == "[]" }
    assert producer != null
    def firstJob = jobs.find { it.spanId == producer.parentId }
    assert firstJob != null
    def firstSql = sqlSpans.find { it.spanId == firstJob.parentId }
    assert firstSql != null
    def secondSql = sqlSpans.find { it != firstSql }
    def secondJob = jobs.find { it.parentId == secondSql.spanId }
    assert secondJob != null
    def firstResultStage = stages.find { it != producer && it.parentId == firstJob.spanId }
    def secondResultStage = stages.find { it.parentId == secondJob.spanId }
    assert firstResultStage != null
    assert secondResultStage != null
    assert firstSql.startTime + firstSql.durationNano <= secondSql.startTime

    traceAssert.span(spans.indexOf(application)) {
      operationName "spark.application"
      spanType "spark"
      errored false
    }
    sqlSpans.each { sql ->
      traceAssert.span(spans.indexOf(sql)) {
        operationName "spark.sql"
        spanType "spark"
        errored false
        childOf(application)
      }
    }
    jobs.each { job ->
      traceAssert.span(spans.indexOf(job)) {
        operationName "spark.job"
        spanType "spark"
        errored false
        childOf(sqlSpans.find { it.spanId == job.parentId })
        // Both jobs depend on the producer, but it runs only for the first job.
        assert span.tags["stage_count"] == 2
      }
    }
    stages.each { stage ->
      traceAssert.span(spans.indexOf(stage)) {
        operationName "spark.stage"
        spanType "spark"
        errored false
        childOf(jobs.find { it.spanId == stage.parentId })
      }
    }

    def jsonSlurper = new JsonSlurper()
    def producerId = producer.tags["stage_id"]
    assert jsonSlurper.parseText(producer.tags["_dd.spark.sql_parent_stage_ids"]) == []
    def planNodes
    planNodes = { plan ->
      [plan] + (plan.children ?: []).collectMany {
        planNodes(it)
      }
    }
    def producerNodes = planNodes(jsonSlurper.parseText(producer.tags["_dd.spark.sql_plan"]))
    assert producerNodes*.node.contains("Exchange")
    assert producerNodes*.node.contains("LocalTableScan")

    [firstResultStage, secondResultStage].each { resultStage ->
      assert jsonSlurper.parseText(resultStage.tags["_dd.spark.sql_parent_stage_ids"]) == [producerId]
      def resultNodes = planNodes(jsonSlurper.parseText(resultStage.tags["_dd.spark.sql_plan"]))
      assert resultNodes.count { it.node == "HashAggregate" } == 1
      assert resultNodes.find { it.node == "HashAggregate" }.nodeDetailString.contains("avg(")
      assert resultNodes.every { it.node != "LocalTableScan" }
      // Spark 3 also attributes shuffle-read metrics to Exchange, but not its producer subtree.
      assert resultNodes.findAll { it.node == "Exchange" }.every { !it.children }
    }
  }

  def "compute a GROUP BY sql query plan"() {
    def sparkSession = SparkSession.builder()
      .config("spark.master", "local[2]")
      .config("spark.sql.shuffle.partitions", "2")
      .getOrCreate()

    def df = generateSampleDataframe(sparkSession)
    df.createOrReplaceTempView("test")

    sparkSession.sql("""
      SELECT string_col, avg(double_col)
      FROM test
      GROUP BY string_col
      ORDER BY avg(double_col) DESC
    """).show()

    sparkSession.stop()

    def firstStagePlan = """
      {
        "node": "Exchange",
        "nodeId": "any",
        "nodeDetailString": "hashpartitioning(string_col#0, 2)",
        "meta": {
          "_dd.unknown_key.0" : {
            "HashPartitioning" : {
              "_dd.unknown_key.0" : [ "string_col#0" ],
              "_dd.unknown_key.1" : 2
            }
          },
          "_dd.unknown_key.2" : "none",
          "_dd.unparsed" : "any"
        },
        "metrics": [
          {
            "data size total (min, med, max)": "any",
            "sum": "any",
            "type": "size"
          }
        ],
        "children": [
          {
            "node": "WholeStageCodegen",
            "nodeId": "any",
            "meta": {"_dd.unparsed": "any"},
            "metrics": [
              {
                "duration total (min, med, max)": "any",
                "sum": "any",
                "type": "timing"
              }
            ],
            "children": [
              {
                "node": "HashAggregate",
                "nodeId": "any",
                "nodeDetailString": "(keys=[string_col#0], functions=[partial_avg(double_col#1)])",
                "meta": {
                  "_dd.unknown_key.0" : "none",
                  "_dd.unknown_key.1" : [ "string_col#0" ],
                  "_dd.unknown_key.2" : [ "partial_avg(double_col#1)" ],
                  "_dd.unknown_key.3" : [ "sum#16", "count#17L" ],
                  "_dd.unknown_key.4" : 0,
                  "_dd.unknown_key.5" : [ "string_col#0", "sum#18", "count#19L" ],
                  "_dd.unparsed" : "any"
                },
                "metrics": [
                  {
                    "aggregate time total (min, med, max)": "any",
                    "sum": "any",
                    "type": "timing"
                  },
                  {
                    "number of output rows": "any",
                    "sum": "any",
                    "type": "sum"
                  },
                  {
                    "avg hash probe (min, med, max)": "any",
                    "sum": "any",
                    "type": "average"
                  },
                  {
                    "peak memory total (min, med, max)": "any",
                    "sum": "any",
                    "type": "size"
                  },
                  {
                    "spill size total (min, med, max)": "any",
                    "sum": "any",
                    "type": "size"
                  }
                ],
                "children": [
                  {
                    "node": "InputAdapter",
                    "nodeId": "any",
                    "meta": {"_dd.unparsed": "any"},
                    "children": [
                      {
                        "node": "LocalTableScan",
                        "nodeId": "any",
                        "nodeDetailString": "[string_col#0, double_col#1]",
                        "meta": {
                          "_dd.unknown_key.0" : [ "string_col#0", "double_col#1" ],
                          "_dd.unknown_key.1" : [ ]
                        },
                        "metrics": [
                          {
                            "number of output rows": "CgkJCCGEEEII8T8SZBJgAAAAAAAA8D8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAPA/GAAaAA==",
                            "sum": 3,
                            "type": "sum"
                          }
                        ]
                      }
                    ]
                  }
                ]
              }
            ]
          }
        ]
      }
    """

    def secondStagePlan = """
      {
        "node": "WholeStageCodegen",
        "nodeId": "any",
        "meta": {"_dd.unparsed": "any"},
        "metrics": [
          {
            "duration total (min, med, max)": "any",
            "sum": "any",
            "type": "timing"
          }
        ],
        "children": [
          {
            "node": "HashAggregate",
            "nodeId": "any",
            "nodeDetailString": "(keys=[string_col#0], functions=[avg(double_col#1)])",
            "meta": {
              "_dd.unknown_key.0" : [ "string_col#0" ],
              "_dd.unknown_key.1" : [ "string_col#0" ],
              "_dd.unknown_key.2" : [ "avg(double_col#1)" ],
              "_dd.unknown_key.3" : [ "avg(double_col#1)#4" ],
              "_dd.unknown_key.4" : 1,
              "_dd.unknown_key.5" : [ "string_col#0", "avg(double_col#1)#4 AS avg(double_col)#5" ],
              "_dd.unparsed" : "any"
            },
            "metrics": [
              {
                "aggregate time total (min, med, max)": "any",
                "sum": "any",
                "type": "timing"
              },
              {
                "avg hash probe (min, med, max)": "any",
                "sum": "any",
                "type": "average"
              },
              {
                "number of output rows": "CgkJCCGEEEII8T8SDBIIAAAAAAAA8D8YFhoAIQAAAAAAAPA/",
                "sum": 2,
                "type": "sum"
              },
              {
                "peak memory total (min, med, max)": "any",
                "sum": "any",
                "type": "size"
              },
              {
                "spill size total (min, med, max)": "any",
                "sum": "any",
                "type": "size"
              }
            ],
            "children": [
              {
                "node": "InputAdapter",
                "nodeId": "any",
                "meta": {"_dd.unparsed": "any"}
              }
            ]
          }
        ]
      }
    """

    expect:
    assertTraces(1) {
      trace(5) {
        span {
          operationName "spark.application"
          spanType "spark"
        }
        span {
          operationName "spark.sql"
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanEquals(secondStagePlan, span.tags["_dd.spark.sql_plan"].toString(), "secondStagePlan")
          assert span.tags["_dd.spark.sql_parent_stage_ids"] == "[0]"
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanEquals(firstStagePlan, span.tags["_dd.spark.sql_plan"].toString(), "firstStagePlan")
          assert span.tags["_dd.spark.sql_parent_stage_ids"] == "[]"
        }
      }
    }
  }

  def "compute a JOIN sql query plan"() {
    def sparkSession = SparkSession.builder()
      .config("spark.master", "local[2]")
      .config("spark.sql.shuffle.partitions", "2")
      .config("spark.sql.autoBroadcastJoinThreshold", "-1")
      .getOrCreate()

    def df = generateSampleDataframe(sparkSession)
    df.createOrReplaceTempView("test")

    sparkSession.sql("""
      SELECT *
      FROM test a
      JOIN test b ON a.string_col = b.string_col
      WHERE a.double_col > 1.2
    """).count()

    sparkSession.stop()

    def firstStagePlan = """
      {
        "node": "Exchange",
        "nodeId": "any",
        "nodeDetailString": "hashpartitioning(string_col#25, 2)",
        "meta": {
          "_dd.unknown_key.0" : {
            "HashPartitioning" : {
              "_dd.unknown_key.0" : [ "string_col#25" ],
              "_dd.unknown_key.1" : 2
            }
          },
          "_dd.unknown_key.2" : "none",
          "_dd.unparsed" : "any"
        },
        "metrics": [
          {
            "data size total (min, med, max)": "any",
            "sum": "any",
            "type": "size"
          }
        ],
        "children": [
          {
            "node": "LocalTableScan",
            "nodeId": "any",
            "nodeDetailString": "[string_col#25]", 
            "meta": {
              "_dd.unknown_key.0" : [ "string_col#25" ],
              "_dd.unknown_key.1" : [ ]
            },
            "metrics": [
              {
                "number of output rows": "any",
                "sum": "any",
                "type": "sum"
              }
            ]
          }
        ]
      }
    """
    def secondStagePlan = """
      {
        "node": "Exchange",
        "nodeId": "any",
        "nodeDetailString": "hashpartitioning(string_col#21, 2)",
        "meta": {
          "_dd.unknown_key.0" : {
            "HashPartitioning" : {
              "_dd.unknown_key.0" : [ "string_col#21" ],
              "_dd.unknown_key.1" : 2
            }
          },
          "_dd.unknown_key.2" : "none",
          "_dd.unparsed" : "any"
        },
        "metrics": [
          {
            "data size total (min, med, max)": "any",
            "sum": "any",
            "type": "size"
          }
        ],
        "children": [
          {
            "node": "LocalTableScan",
            "nodeId": "any",
            "nodeDetailString": "[string_col#21]", 
            "meta": {
              "_dd.unknown_key.0" : [ "string_col#21" ],
              "_dd.unknown_key.1" : [ ]
            },
            "metrics": [
              {
                "number of output rows": "any",
                "sum": "any",
                "type": "sum"
              }
            ]
          }
        ]
      }
    """
    def thirdStagePlan = """
      {
        "node": "Exchange",
        "nodeId": "any",
        "nodeDetailString": "SinglePartition",
        "meta": {
          "_dd.unknown_key.0" : "SinglePartition",
          "_dd.unknown_key.2" : "none",
          "_dd.unparsed" : "any"
        },
        "metrics": [
          {
            "data size total (min, med, max)": "any",
            "sum": "any",
            "type": "size"
          }
        ],
        "children": [
          {
            "node": "WholeStageCodegen",
            "nodeId": "any",
            "meta": {"_dd.unparsed": "any"},
            "metrics": [
              {
                "duration total (min, med, max)": "any",
                "sum": "any",
                "type": "timing"
              }
            ],
            "children": [
              {
                "node": "HashAggregate",
                "nodeId": "any",
                "nodeDetailString": "(keys=[], functions=[partial_count(1)])",
                "meta": {
                  "_dd.unknown_key.0" : "none",
                  "_dd.unknown_key.1" : [ ],
                  "_dd.unknown_key.2" : [ "partial_count(1)" ],
                  "_dd.unknown_key.3" : [ "count#38L" ],
                  "_dd.unknown_key.4" : 0,
                  "_dd.unknown_key.5" : [ "count#39L" ],
                  "_dd.unparsed" : "any"
                },
                "metrics": [
                  {
                    "aggregate time total (min, med, max)": "any",
                    "sum": "any",
                    "type": "timing"
                  },
                  {
                    "number of output rows": "any",
                    "sum": "any",
                    "type": "sum"
                  },
                  {
                    "spill size total (min, med, max)": "any",
                    "sum": "any",
                    "type": "size"
                  },
                  {
                    "avg hash probe (min, med, max)": "any",
                    "sum": "any",
                    "type": "average"
                  },
                  {
                    "peak memory total (min, med, max)": "any",
                    "sum": "any",
                    "type": "size"
                  }
                ],
                "children": [
                  {
                    "node": "Project",
                    "nodeId": "any",
                    "meta": {
                      "_dd.unknown_key.0" : [ ],
                      "_dd.unparsed" : "any"
                    },
                    "children": [
                      {
                        "node": "SortMergeJoin",
                        "nodeId": "any",
                        "nodeDetailString": "[string_col#21], [string_col#25], Inner",
                        "meta": {
                          "_dd.unknown_key.0" : [ "string_col#21" ],
                          "_dd.unknown_key.1" : [ "string_col#25" ],
                          "_dd.unknown_key.2" : "Inner",
                          "_dd.unknown_key.3" : "none",
                          "_dd.unparsed" : "any"
                        },
                        "metrics": [
                          {
                            "number of output rows": "any",
                            "sum": "any",
                            "type": "sum"
                          }
                        ],
                        "children": [
                          {
                            "node": "InputAdapter",
                            "nodeId": "any",
                            "meta": {"_dd.unparsed": "any"},
                            "children": [
                              {
                                "node": "WholeStageCodegen",
                                "nodeId": "any",
                                "meta": {"_dd.unparsed": "any"},
                                "metrics": [
                                  {
                                    "duration total (min, med, max)": "any",
                                    "sum": "any",
                                    "type": "timing"
                                  }
                                ],
                                "children": [
                                  {
                                    "node": "Sort",
                                    "nodeId": "any",
                                    "nodeDetailString": "[string_col#21 ASC NULLS FIRST], false, 0",
                                    "meta": {
                                      "_dd.unknown_key.0" : [ "string_col#21 ASC NULLS FIRST" ],
                                      "_dd.unknown_key.1" : false,
                                      "_dd.unknown_key.3" : 0,
                                      "_dd.unparsed" : "any"
                                    },
                                    "metrics": [
                                      {
                                        "spill size total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "size"
                                      },
                                      {
                                        "peak memory total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "size"
                                      },
                                      {
                                        "sort time total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "timing"
                                      }
                                    ],
                                    "children": [
                                      {
                                        "node": "InputAdapter",
                                        "nodeId": "any",
                                        "meta": {"_dd.unparsed": "any"}
                                      }
                                    ]
                                  }
                                ]
                              }
                            ]
                          },
                          {
                            "node": "InputAdapter",
                            "nodeId": "any",
                            "meta": {"_dd.unparsed": "any"},
                            "children": [
                              {
                                "node": "WholeStageCodegen",
                                "nodeId": "any",
                                "meta": {"_dd.unparsed": "any"},
                                "metrics": [
                                  {
                                    "duration total (min, med, max)": "any",
                                    "sum": "any",
                                    "type": "timing"
                                  }
                                ],
                                "children": [
                                  {
                                    "node": "Sort",
                                    "nodeId": "any",
                                    "nodeDetailString": "[string_col#25 ASC NULLS FIRST], false, 0",
                                    "meta": {
                                      "_dd.unknown_key.0" : [ "string_col#25 ASC NULLS FIRST" ],
                                      "_dd.unknown_key.1" : false,
                                      "_dd.unknown_key.3" : 0,
                                      "_dd.unparsed" : "any"
                                    },
                                    "metrics": [
                                      {
                                        "spill size total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "size"
                                      },
                                      {
                                        "peak memory total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "size"
                                      },
                                      {
                                        "sort time total (min, med, max)": "any",
                                        "sum": "any",
                                        "type": "timing"
                                      }
                                    ],
                                    "children": [
                                      {
                                        "node": "InputAdapter",
                                        "nodeId": "any",
                                        "meta": {"_dd.unparsed": "any"}
                                      }
                                    ]
                                  }
                                ]
                              }
                            ]
                          }
                        ]
                      }
                    ]
                  }
                ]
              }
            ]
          }
        ]
      }
    """
    def fourthStagePlan = """
      {
        "node": "WholeStageCodegen",
        "nodeId": "any",
        "meta": {"_dd.unparsed": "any"},
        "metrics": [
          {
            "duration total (min, med, max)": "any",
            "sum": "any",
            "type": "timing"
          }
        ],
        "children": [
          {
            "node": "HashAggregate",
            "nodeId": "any",
            "nodeDetailString": "(keys=[], functions=[count(1)])",
            "meta": {
              "_dd.unknown_key.0" : [ ],
              "_dd.unknown_key.1" : [ ],
              "_dd.unknown_key.2" : [ "count(1)" ],
              "_dd.unknown_key.3" : [ "count(1)#35L" ],
              "_dd.unknown_key.4" : 0,
              "_dd.unknown_key.5" : [ "count(1)#35L AS count#36L" ],
              "_dd.unparsed" : "any"
            },
            "metrics": [
              {
                "number of output rows": "CgkJCCGEEEII8T8SDBIIAAAAAAAA8D8YABoA",
                "sum": 1,
                "type": "sum"
              }
            ],
            "children": [
              {
                "node": "InputAdapter",
                "nodeId": "any",
                "meta": {"_dd.unparsed": "any"}
              }
            ]
          }
        ]
      }
    """

    expect:
    assertTraces(1) {
      trace(7) {
        span {
          operationName "spark.application"
          spanType "spark"
        }
        span {
          operationName "spark.sql"
          spanType "spark"
          childOf(span(0))
        }
        span {
          operationName "spark.job"
          spanType "spark"
          childOf(span(1))
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanSubset(fourthStagePlan, span.tags["_dd.spark.sql_plan"].toString(), "fourthStagePlan")
          assert span.tags["_dd.spark.sql_parent_stage_ids"] == "[2]"
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanEquals(thirdStagePlan, span.tags["_dd.spark.sql_plan"].toString(), "thirdStagePlan")
          assert ["[0, 1]", "[1, 0]"].contains(span.tags["_dd.spark.sql_parent_stage_ids"])
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanIn([firstStagePlan, secondStagePlan], span.tags["_dd.spark.sql_plan"].toString(), "secondStagePlan")
          assert span.tags["_dd.spark.sql_parent_stage_ids"] == "[]"
        }
        span {
          operationName "spark.stage"
          spanType "spark"
          childOf(span(2))
          assertStringSQLPlanIn([firstStagePlan, secondStagePlan], span.tags["_dd.spark.sql_plan"].toString(), "firstStagePlan")
          assert span.tags["_dd.spark.sql_parent_stage_ids"] == "[]"
        }
      }
    }
  }
}
