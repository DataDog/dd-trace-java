package datadog.gradle.plugin.ci

import datadog.gradle.plugin.GradleFixture
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome.SKIPPED
import org.junit.jupiter.api.Test
import org.tabletest.junit.TableTest
import kotlin.math.abs

class TestSuiteSlotShardingTest : GradleFixture() {
  @TableTest(
    """
    Scenario               | Git filtering | Unaffected project's test runs
    Full test run          | false         | true
    Only one suite changed | true          | false
    """,
  )
  fun `suite shards execute exactly the original aggregate test tasks`(gitFiltering: Boolean, runsUnaffectedProject: Boolean) {
    setupAggregate("inst", "unaffected")
    writeFile(
      "inst/build.gradle.kts",
      """
      import datadog.gradle.plugin.ci.useSuiteShard

      plugins { java }

      val changed by sourceSets.creating
      val unchanged by sourceSets.creating
      val legacy = recordingTest("test_legacy", changed)
      val forked = recordingTest("test_legacyForkedTest", changed) {
        useSuiteShard(legacy.name)
      }
      val sibling = recordingTest("siblingTest", unchanged)

      val probe = recordingTest("agentProbe", unchanged)
      val prepare = tasks.register("prepare") { dependsOn(probe) }
      val reactor = recordingTest("latestReactorTest", unchanged)
      val latest = recordingTest("latestDepTest", changed) {
        dependsOn(prepare)
        finalizedBy(reactor)
      }

      tasks.register("allTests") { dependsOn(legacy, forked, sibling) }
      tasks.register("allLatestDepTests") { dependsOn(latest, reactor) }
      """ + recordingTestHelper,
    )
    writeJavaSource("Changed", "class Changed {}", "changed", "inst")
    writeJavaSource("Unchanged", "class Unchanged {}", "unchanged", "inst")
    setupDefaultTestProject("unaffected")

    val gitArgs = if (gitFiltering) {
      initGitRepo()
      writeJavaSource("Changed", "class Changed { void updated() {} }", "changed", "inst")
      commitAll("Modify only the changed suite")
      arrayOf("-PgitBaseRef=HEAD~1")
    } else {
      emptyArray()
    }
    val targets = arrayOf("ciTest", "ciLatestDepTest", "--rerun-tasks", "--no-build-cache")
    val baseline = executedTests(run(*targets, *gitArgs))
    val expected = listOf(
      ":inst:test_legacy",
      ":inst:test_legacyForkedTest",
      ":inst:siblingTest",
      ":inst:latestDepTest",
      ":inst:latestReactorTest",
      ":inst:agentProbe",
    ) + if (runsUnaffectedProject) listOf(":unaffected:test") else emptyList()
    assertThat(baseline).containsExactlyInAnyOrderElementsOf(expected)

    val totalSlots = 4
    // Sorted units for ciTest: :inst:siblingTest (1), :inst:test_legacy (2), :unaffected (3).
    val siblingSlot = 1
    val legacySlot = 2
    val unaffectedSlot = 3
    val bySlot = (1..totalSlots).associateWith {
      val args = arrayOf("--rerun-tasks", "--no-build-cache", *gitArgs, "-Pslot=$it/$totalSlots")
      val result = run("ciTest", *args)
      val latest = run(":ciLatestDepTest", *args)
      if (it != unaffectedSlot) {
        assertThat(result.output).doesNotContain("CONFIGURED :unaffected:test")
      }
      if (gitFiltering && it != siblingSlot && it != legacySlot) {
        assertThat(result.output).doesNotContain("Selecting :inst:allTests", "Skipping :inst:allTests")
      }
      executedTests(result) + executedTests(latest)
    }
    // List comparison checks both the union and that each action ran exactly once.
    assertThat(bySlot.values.flatten()).containsExactlyInAnyOrderElementsOf(baseline)

    assertThat(bySlot.getValue(legacySlot)).contains(":inst:test_legacy", ":inst:test_legacyForkedTest")
    assertThat(bySlot.getValue(siblingSlot)).contains(":inst:siblingTest")
    if (runsUnaffectedProject) {
      assertThat(bySlot.getValue(unaffectedSlot)).contains(":unaffected:test")
    }

    val relationshipSlot = bySlot.values.single { ":inst:latestDepTest" in it }
    assertThat(relationshipSlot).containsSubsequence(":inst:agentProbe", ":inst:latestDepTest", ":inst:latestReactorTest")
  }

  @Test
  fun `checks and direct tests use the project hash slot`() {
    setupAggregate("modA", "modB")
    setupDefaultTestProject("modA")
    setupDefaultTestProject("modB")

    val totalSlots = 8
    val projectSlot = slotFor(":modA", totalSlots)
    val checkResult = run("ciCheck", "-Pslot=$projectSlot/$totalSlots")
    assertThat(executedTests(checkResult)).containsExactly(":modA:test")
    assertThat(checkResult.task(":modB:check")).isNull()

    val otherSlot = (projectSlot % totalSlots) + 1
    assertThat(executedTests(run(":modA:test", "-Pslot=$projectSlot/$totalSlots", "--rerun-tasks")))
      .containsExactly(":modA:test")
    val wrongSlotResult = run(":modA:test", "-Pslot=$otherSlot/$totalSlots", "--rerun-tasks")
    assertThat(executedTests(wrongSlotResult)).isEmpty()
    assertThat(wrongSlotResult.task(":modA:test")?.outcome).isEqualTo(SKIPPED)
  }

  @TableTest(
    """
    Scenario               | Targets
    default test           | plainTest
    default latest         | plainLatestDepTest
    default with check     | plainTest plainCheck
    test with check        | :ciTest ciCheck
    latest with check      | :ciCheck ciLatestDepTest
    linked test and latest | ciTest :ciLatestDepTest
    """,
  )
  fun `default and overlapping aggregates schedule each test only on its project slot`(targets: String) {
    setupAggregate("multi")
    writeFile(
      "multi/build.gradle.kts",
      """
      plugins { java }

      val extraSuite = recordingTest("extraTest", sourceSets.test.get())
      val latest = recordingTest("latestDepTest", sourceSets.test.get()) { dependsOn(extraSuite) }
      tasks.register("allTests") { dependsOn(extraSuite) }
      tasks.register("allLatestDepTests") { dependsOn(latest) }
      tasks.check { dependsOn(extraSuite, latest) }
      tasks.test { enabled = false }
      """ + recordingTestHelper,
    )
    writeJavaSource("Sample", "class Sample {}", "test", "multi")
    val expected = if (targets == "plainTest") listOf(":multi:extraTest") else listOf(":multi:extraTest", ":multi:latestDepTest")
    val totalSlots = 3
    for (slot in 1..totalSlots) {
      val result = run(*targets.split(" ").toTypedArray(), "--rerun-tasks", "-Pslot=$slot/$totalSlots")
      if (slot == slotFor(":multi", totalSlots)) {
        assertThat(executedTests(result)).containsExactlyElementsOf(expected)
      } else {
        assertThat(executedTests(result)).isEmpty()
        assertThat(result.task(":multi:extraTest")).isNull()
        assertThat(result.task(":multi:latestDepTest")).isNull()
      }
    }
  }

  @Test
  fun `jacoco project retains project placement for its tests and coverage tasks`() {
    setupAggregate("core")
    writeFile(
      "core/build.gradle.kts",
      """
      plugins {
        java
        jacoco
      }

      val extraTest = recordingTest("extraTest", sourceSets.test.get())
      tasks.register("allTests") { dependsOn(tasks.test, extraTest) }
      """ + recordingTestHelper,
    )
    val totalSlots = 8

    val selected = run("ciTest", "-PcheckCoverage", "-Pslot=1/$totalSlots", "--dry-run").output
    assertThat(selected).contains(
      ":core:test SKIPPED",
      ":core:extraTest SKIPPED",
      ":core:jacocoTestReport SKIPPED",
      ":core:jacocoTestCoverageVerification SKIPPED",
    )
    val other = run("ciTest", "-PcheckCoverage", "-Pslot=2/$totalSlots", "--dry-run").output
    assertThat(other).contains(":ciTest SKIPPED").doesNotContain(":core:")
  }

  @Test
  fun `tests reached only through coverage tasks run in the project slot`() {
    setupAggregate("core")
    writeFile(
      "core/build.gradle.kts",
      """
      plugins {
        java
        jacoco
      }

      tasks.test {
        actions.clear()
        doLast { println("EXECUTED " + path) }
      }
      val latest = recordingTest("latestDepTest", sourceSets.test.get())
      tasks.register("allLatestDepTests") { dependsOn(latest) }
      // Disabled to schedule the coverage dependencies without resolving the JaCoCo tool or agent.
      tasks.withType<Test>().configureEach {
        extensions.configure<JacocoTaskExtension> { isEnabled = false }
      }
      tasks.jacocoTestReport {
        enabled = false
        dependsOn(tasks.test)
      }
      tasks.jacocoTestCoverageVerification { enabled = false }
      """ + recordingTestHelper,
    )
    writeJavaSource("Sample", "class Sample {}", "test", "core")

    assertThat(executedTests(run("ciLatestDepTest", "-PcheckCoverage", "-Pslot=1/2")))
      .containsExactlyInAnyOrder(":core:test", ":core:latestDepTest")
    assertThat(executedTests(run("ciLatestDepTest", "-PcheckCoverage", "-Pslot=2/2"))).isEmpty()
  }

  @Test
  fun `tests requested alongside an aggregate run exactly once across slots`() {
    setupAggregate("one", "two")
    writeSettings(
      """
      rootProject.name = "ci-sharding"
      include(":one", ":two", ":outside")
      """,
    )
    setupDefaultTestProject("one")
    setupDefaultTestProject("two")
    setupDefaultTestProject("outside")
    val targets = arrayOf("ciTest", ":two:test", ":outside:test", "--rerun-tasks")
    val expected = listOf(":one:test", ":two:test", ":outside:test")

    val totalSlots = 3
    val bySlot = (1..totalSlots).associateWith { executedTests(run(*targets, "-Pslot=$it/$totalSlots")) }
    assertThat(bySlot.values.flatten()).containsExactlyInAnyOrderElementsOf(expected)
    // The aggregate places :one and :two via round-robin; :outside uses its project hash slot.
    assertThat(bySlot.getValue(1)).contains(":one:test")
    assertThat(bySlot.getValue(2)).contains(":two:test")
    assertThat(bySlot.getValue(slotFor(":outside", totalSlots))).contains(":outside:test")

    assertThat(executedTests(run(*targets, "-Pslot=1/1"))).containsExactlyInAnyOrderElementsOf(expected)
  }

  @Test
  fun `default suite and suites sharing setup are grouped and non-split projects stay lazy`() {
    setupAggregate("multi", "plain")
    writeFile(
      "multi/build.gradle.kts",
      """
      import datadog.gradle.plugin.ci.useSuiteShard

      plugins { java }

      tasks.test {
        actions.clear()
        doLast { println("EXECUTED " + path) }
      }
      val forked = recordingTest("forkedTest", sourceSets.test.get()) { useSuiteShard("test") }
      val integration = recordingTest("integrationTest", sourceSets.test.get())
      val buildApp = tasks.register("buildApp") { doLast { println("EXECUTED " + path) } }
      val app = recordingTest("appTest", sourceSets.test.get()) { dependsOn(buildApp) }
      val otherApp = recordingTest("otherAppTest", sourceSets.test.get()) { dependsOn(buildApp) }
      val latest = recordingTest("latestDepTest", sourceSets.test.get())

      tasks.register("allTests") { dependsOn(tasks.test, forked, integration, app, otherApp) }
      tasks.register("allLatestDepTests") { dependsOn(latest) }
      """ + recordingTestHelper,
    )
    writeJavaSource("Sample", "class Sample {}", "test", "multi")
    writeFile(
      "plain/build.gradle.kts",
      """
      plugins { java }

      tasks.test {
        println("CONFIGURED " + path)
        actions.clear()
        doLast { println("EXECUTED " + path) }
      }
      val latest = tasks.register<Test>("latestDepTest") {
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        actions.clear()
      }
      tasks.register("allTests") { dependsOn(tasks.test) }
      tasks.register("allLatestDepTests") { dependsOn(latest) }
      """,
    )
    writeJavaSource("Sample", "class Sample {}", "test", "plain")

    val totalSlots = 8
    // Sorted units for ciTest: :multi (1), :multi:appTest (2), :multi:integrationTest (3), :plain (4).
    val projectSlot = 1
    val appSlot = 2
    val integrationSlot = 3
    val plainSlot = 4

    val bySlot = (1..totalSlots).associateWith {
      val result = run("ciTest", "--rerun-tasks", "-Pslot=$it/$totalSlots")
      if (it != plainSlot) {
        // A project whose aggregate only runs its default suite is not set up on other runners.
        assertThat(result.output).doesNotContain("CONFIGURED :plain:test")
      }
      executedTests(result)
    }
    assertThat(bySlot.values.flatten()).containsExactlyInAnyOrder(
      ":multi:test",
      ":multi:forkedTest",
      ":multi:integrationTest",
      ":multi:buildApp",
      ":multi:appTest",
      ":multi:otherAppTest",
      ":plain:test",
    )
    assertThat(bySlot.getValue(projectSlot)).contains(":multi:test", ":multi:forkedTest")
    assertThat(bySlot.getValue(appSlot)).contains(":multi:buildApp", ":multi:appTest", ":multi:otherAppTest")
    assertThat(bySlot.getValue(integrationSlot)).contains(":multi:integrationTest")
    assertThat(bySlot.getValue(plainSlot)).contains(":plain:test")
  }

  @Test
  fun `a root aggregate that is not scheduled selects no suites`() {
    setupAggregate("multi")
    writeFile(
      "multi/build.gradle.kts",
      """
      plugins { java }

      val integration = recordingTest("integrationTest", sourceSets.test.get())
      tasks.register("allTests") { dependsOn(tasks.test, integration) }
      """ + recordingTestHelper,
    )
    val totalSlots = 8
    val otherSlot = (slotFor(":multi", totalSlots) % totalSlots) + 1

    // Excluding the aggregate configures it without scheduling it.
    val result = run(":multi:integrationTest", "-x", ":ciTest", "--rerun-tasks", "-Pslot=$otherSlot/$totalSlots")
    assertThat(executedTests(result)).isEmpty()
    assertThat(result.task(":multi:integrationTest")?.outcome).isEqualTo(SKIPPED)
  }

  @Test
  fun `inferred links between suite groups fail the build`() {
    setupAggregate("linked")
    writeFile(
      "linked/build.gradle.kts",
      """
      plugins { java }

      val b = recordingTest("bTest", sourceSets.test.get())
      // Consuming the outputs of another test is an inferred dependency, invisible to grouping.
      val a = recordingTest("aTest", sourceSets.test.get()) { inputs.files(b) }
      tasks.register("allTests") { dependsOn(a, b) }
      """ + recordingTestHelper,
    )
    val totalSlots = 4

    val result = run("ciTest", "--dry-run", "-Pslot=1/$totalSlots", expectFailure = true)
    assertThat(result.output)
      .contains("These Test dependencies cross -Pslot sharding groups")
      .contains(":linked:aTest -> :linked:bTest")
  }

  @Test
  fun `inferred links to tests in another project fail the build`() {
    setupAggregate("consumer", "provider")
    setupDefaultTestProject("provider")
    writeFile(
      "consumer/build.gradle.kts",
      """
      plugins { java }

      val extraSuite = recordingTest("extraTest", sourceSets.test.get()) {
        inputs.files(project(":provider").tasks.named("test"))
      }
      tasks.register("allTests") { dependsOn(tasks.test, extraSuite) }
      """ + recordingTestHelper,
    )
    val totalSlots = 4
    // Sorted units: :consumer (1), :consumer:extraTest (2), :provider (3).
    val result = run("ciTest", "--dry-run", "-Pslot=2/$totalSlots", expectFailure = true)
    assertThat(result.output)
      .contains("These Test dependencies cross -Pslot sharding groups")
      .contains(":consumer:extraTest -> :provider:test")
  }

  @Test
  fun `grouping ignores configurations and non-task providers in dependsOn`() {
    setupAggregate("deps")
    writeFile(
      "deps/build.gradle.kts",
      """
      plugins { java }

      val resConf = configurations.create("resConf") {
        isCanBeConsumed = false
        isCanBeResolved = true
        incoming.beforeResolve { error("Configuration must not be resolved during grouping") }
      }
      val setup = tasks.register("setup") {
        dependsOn(resConf, configurations.named(resConf.name))
      }
      abstract class Producer : DefaultTask() {
        @get:OutputFile
        abstract val outFile: RegularFileProperty
        @TaskAction fun produce() { outFile.get().asFile.writeText("ok") }
      }
      val producer = tasks.register<Producer>("producer") {
        outFile.set(layout.buildDirectory.file("out.txt"))
      }
      val extraSuite = recordingTest("extraTest", sourceSets.test.get()) {
        dependsOn(setup)
        dependsOn(producer.flatMap { it.outFile.map { f -> f.asFile.readText() } })
      }
      tasks.register("allTests") { dependsOn(tasks.test, extraSuite) }
      """ + recordingTestHelper,
    )
    val totalSlots = 4

    val result = run("ciTest", "--dry-run", "-Pslot=3/$totalSlots")
    assertThat(result.output).contains("BUILD SUCCESSFUL")
  }

  @TableTest(
    """
    Scenario        | Lazy dependency
    Callable        | Callable { prepare }
    Task collection | tasks.withType<Sync>()
    """,
  )
  fun `deferred task dependencies keep the aggregate on its project slot`(dependency: String) {
    setupAggregate("multi")
    writeFile(
      "multi/build.gradle.kts",
      """
      import java.util.concurrent.Callable

      plugins { java }

      val prepare = tasks.register<Sync>("prepareApp") { println("CONFIGURED " + path) }
      val extraSuite = recordingTest("extraTest", sourceSets.test.get()) { dependsOn($dependency) }
      tasks.register("allTests") { dependsOn(tasks.test, extraSuite) }
      """ + recordingTestHelper,
    )
    val totalSlots = 5

    val other = run("ciTest", "--dry-run", "-Pslot=2/$totalSlots")
    assertThat(other.output).contains(":ciTest SKIPPED")
      .doesNotContain("CONFIGURED :multi:prepareApp", ":multi:extraTest SKIPPED")
    val owner = run("ciTest", "--dry-run", "-Pslot=1/$totalSlots")
    assertThat(owner.output).contains(":multi:prepareApp SKIPPED", ":multi:extraTest SKIPPED", ":multi:test SKIPPED")
  }

  @Test
  fun `round-robin distributes projects uniformly across slots`() {
    val projects = (1..8).map { "mod$it" }.toTypedArray()
    setupAggregate(*projects)
    projects.forEach(::setupDefaultTestProject)

    val totalSlots = 4
    val counts = (1..totalSlots).map { executedTests(run("ciTest", "--rerun-tasks", "-Pslot=$it/$totalSlots")).size }
    assertThat(counts).containsExactly(2, 2, 2, 2)
  }

  @Test
  fun `excluded finalizer tasks do not break task graph traversal`() {
    setupAggregate("plain", "split")
    writeFile(
      "plain/build.gradle.kts",
      """
      plugins { java }

      val cleanup = tasks.register("cleanup")
      tasks.test {
        actions.clear()
        doLast { println("EXECUTED " + path) }
        finalizedBy(cleanup)
      }
      tasks.register("allTests") { dependsOn(tasks.test) }
      """,
    )
    writeFile(
      "split/build.gradle.kts",
      """
      plugins { java }

      val cleanup = tasks.register("cleanup")
      val extraSuite = recordingTest("extraTest", sourceSets.test.get()) { finalizedBy(cleanup) }
      tasks.test {
        actions.clear()
        doLast { println("EXECUTED " + path) }
      }
      tasks.register("allTests") { dependsOn(tasks.test, extraSuite) }
      """ + recordingTestHelper,
    )
    writeJavaSource("Sample", "class Sample {}", "test", "plain")
    writeJavaSource("Sample", "class Sample {}", "test", "split")

    assertThat(executedTests(run("ciTest", "-x", "cleanup", "-Pslot=1/2")))
      .containsExactlyInAnyOrder(":plain:test", ":split:extraTest")
    assertThat(executedTests(run("ciTest", "-x", "cleanup", "-Pslot=2/2")))
      .containsExactly(":split:test")
  }

  @TableTest(
    """
    Scenario                    | Slot
    zero selected slot          | 0/4
    selected slot exceeds total | 5/4
    negative selected slot      | -1/4
    """,
  )
  fun `out-of-range slot falls back to selecting all projects`(slot: String) {
    setupAggregate("one", "two")
    setupDefaultTestProject("one")
    setupDefaultTestProject("two")

    assertThat(executedTests(run("ciTest", "-Pslot=$slot")))
      .containsExactlyInAnyOrder(":one:test", ":two:test")
  }

  private fun setupAggregate(vararg projects: String) {
    val projectPaths = projects.joinToString { "\":$it\"" }
    writeSettings(
      """
      rootProject.name = "ci-sharding"
      include($projectPaths)
      """,
    )
    writeRootProject(
      """
      import datadog.gradle.plugin.ci.testAggregate

      plugins { id("dd-trace-java.ci-jobs") }

      testAggregate("ci", listOf($projectPaths), shardBySuite = true)
      testAggregate("plain", listOf($projectPaths))
      """,
    )
  }

  private fun setupDefaultTestProject(project: String) {
    writeFile(
      "$project/build.gradle.kts",
      """
      plugins { java }

      tasks.test {
        println("CONFIGURED " + path)
        actions.clear()
        doLast { println("EXECUTED " + path) }
      }
      tasks.register("allTests") { dependsOn(tasks.test) }
      """,
    )
    writeJavaSource("Sample", "class Sample {}", "test", project)
  }

  private fun executedTests(result: BuildResult): List<String> {
    assertThat(result.output).doesNotContain("BUILD FAILED")
    return result.output.lineSequence()
      .filter { it.startsWith("EXECUTED ") }
      .map { it.removePrefix("EXECUTED ") }
      .toList()
  }

  private fun slotFor(key: String, totalSlots: Int): Int = abs(key.hashCode() % totalSlots) + 1

  // Use Test tasks with a deterministic action so the fixture exercises task execution and
  // onlyIf without downloading an external test engine.
  private val recordingTestHelper = """

      fun recordingTest(name: String, sources: SourceSet, configure: Test.() -> Unit = {}) =
        tasks.register<Test>(name) {
          testClassesDirs = sources.output.classesDirs
          classpath = sources.runtimeClasspath
          actions.clear()
          doLast { println("EXECUTED " + path) }
          configure()
        }
  """
}
