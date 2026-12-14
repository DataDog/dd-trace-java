package datadog.gradle.plugin.muzzle

import datadog.gradle.plugin.MavenRepoFixture
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.TaskOutcome.SUCCESS
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText

class MuzzlePluginFunctionalTest : MuzzlePluginTestFixture() {
  @ParameterizedTest
  @ValueSource(strings = [":dd-java-agent:runMuzzle", "dd-java-agent:runMuzzle"])
  fun `nested aggregate plans descendant instrumentation checks`(taskName: String) {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      muzzle { pass { coreJdk() } }
      """
    )
    writeNoopScanPlugin()
    writeFile(
      "dd-java-agent/build.gradle.kts",
      """
      tasks.register("runMuzzle") { dependsOn(":dd-java-agent:instrumentation:demo:muzzle") }
      """
    )
    val result = run(taskName)
    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome).isEqualTo(SUCCESS)
  }

  @Test
  fun `planning sees directives configured after project evaluation`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      """
    )
    writeNoopScanPlugin()
    writeRootProject(
      """
      plugins { id("dd-trace-java.muzzle") apply false }
      gradle.projectsEvaluated {
        project(":dd-java-agent:instrumentation:demo").extensions.configure<datadog.gradle.plugin.muzzle.MuzzleExtension> {
          pass { coreJdk() }
        }
      }
      """
    )
    val result = run(":dd-java-agent:instrumentation:demo:muzzle")
    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome).isEqualTo(SUCCESS)
  }

  @ParameterizedTest
  @ValueSource(strings = ["--no-configuration-cache", "--configuration-cache"])
  fun `matching modules share Maven metadata within each build`(cacheFlag: String) {
    val repository = createMavenRepoFixture()
    repository.publishVersions("com.example.test", "shared-lib", listOf("1.0.0", "2.0.0", "3.0.0"))
    val metadataRequests = AtomicInteger()
    MockWebServer().use { server ->
      server.setDispatcher(object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val path = request.path.orEmpty().removePrefix("/")
          if (path == "com/example/test/shared-lib/maven-metadata.xml") {
            metadataRequests.incrementAndGet()
          }
          val file = repository.repoDir.resolve(path)
          return if (file.isFile) {
            MockResponse().setBody(Buffer().write(file.readBytes()))
          } else {
            MockResponse().setResponseCode(404)
          }
        }
      })
      server.start(InetAddress.getByName("127.0.0.1"), 0)
      val script = """
        plugins { id("java"); id("dd-trace-java.muzzle") }
        repositories { maven { url = uri("${repository.repoUrl}") } }
        muzzle {
          pass { group = "com.example.test"; module = "shared-lib"; versions = "[1.0,3.0)" }
        }
      """
      writeProject(script)
      addSubproject("dd-java-agent:instrumentation:other", script.replace("[1.0,3.0)", "[1.0,4.0)"))
      val env = mapOf("MAVEN_REPOSITORY_PROXY" to "http://127.0.0.1:${server.port}/")

      val unrelated = run(":dd-java-agent:instrumentation:demo:tasks", "--all", env = env)
      assertThat(unrelated.output).contains("BUILD SUCCESSFUL").doesNotContain("muzzle-end")
      assertThat(metadataRequests.get()).isZero()

      fun assertChecks(output: String, versions: List<String>) {
        for (module in listOf("demo", "other")) {
          for (version in versions) {
            assertThat(output)
              .contains(":dd-java-agent:instrumentation:$module:muzzle-AssertPass-com.example.test-shared-lib-$version SKIPPED")
          }
        }
        assertThat(output)
          .contains(":dd-java-agent:instrumentation:other:muzzle-AssertPass-com.example.test-shared-lib-3.0.0 SKIPPED")
          .doesNotContain(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-shared-lib-3.0.0")
      }

      repeat(2) { build ->
        val result = run("muzzle", "--dry-run", "--parallel", cacheFlag, "--configuration-cache-problems=fail", env = env)
        assertThat(result.output).contains("BUILD SUCCESSFUL")
        assertChecks(result.output, listOf("1.0.0", "2.0.0"))
        assertThat(metadataRequests.get()).isEqualTo(build + 1)
        if (cacheFlag == "--configuration-cache" && build == 1) {
          assertThat(result.output).contains("Reusing configuration cache")
        }
      }
      repository.publishVersions("com.example.test", "shared-lib", listOf("2.1.0"))
      val refreshed = run("muzzle", "--dry-run", "--parallel", cacheFlag, "--configuration-cache-problems=fail", env = env)
      assertThat(refreshed.output).contains("BUILD SUCCESSFUL").doesNotContain("Reusing configuration cache")
      assertChecks(refreshed.output, listOf("1.0.0", "2.0.0", "2.1.0"))
      // A cache miss revalidates the old input and then obtains a fresh provider for the new graph.
      assertThat(metadataRequests.get()).isEqualTo(if (cacheFlag == "--configuration-cache") 4 else 3)
    }
  }

  @Test
  fun `cached planning retries missing ranges and uses refreshed metadata for inverse checks`() {
    val repository = createMavenRepoFixture()
    val metadataPath = "com/example/test/shared-lib/maven-metadata.xml"
    val metadata = repository.repoDir.resolve(metadataPath)
    repository.publishVersions("com.example.test", "shared-lib", listOf("1.0.0"))
    val staleMetadata = metadata.readText()
    repository.publishVersions("com.example.test", "shared-lib", listOf("2.0.0", "3.0.0"))

    val metadataRequests = AtomicInteger()
    MockWebServer().use { server ->
      server.setDispatcher(object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          if (request.path != "/$metadataPath") {
            return MockResponse().setResponseCode(404)
          }
          // Return stale metadata for the shared lookup and the first range lookup.
          val requestNumber = metadataRequests.incrementAndGet()
          return MockResponse().setBody(if (requestNumber % 3 == 0) metadata.readText() else staleMetadata)
        }
      })
      server.start(InetAddress.getByName("127.0.0.1"), 0)
      val script = """
        plugins { id("java"); id("dd-trace-java.muzzle") }
        repositories { maven { url = uri("${repository.repoUrl}") } }
        muzzle {
          pass { group = "com.example.test"; module = "shared-lib"; versions = "[2.0,3.0)"; assertInverse = true }
        }
      """
      writeProject(script)
      addSubproject("dd-java-agent:instrumentation:other", script)
      val environment = mapOf("MAVEN_REPOSITORY_PROXY" to "http://127.0.0.1:${server.port}/")
      val args = arrayOf("muzzle", "--dry-run", "--parallel", "--configuration-cache")

      listOf("Configuration cache entry stored", "Reusing configuration cache").forEachIndexed { build, cacheStatus ->
        val result = run(*args, env = environment)
        assertThat(result.output).contains(cacheStatus, "BUILD SUCCESSFUL")
        for (module in listOf("demo", "other")) {
          val path = ":dd-java-agent:instrumentation:$module:muzzle"
          assertThat(result.output).contains(
            "$path-AssertPass-com.example.test-shared-lib-2.0.0 SKIPPED",
            "$path-AssertFail-com.example.test-shared-lib-1.0.0 SKIPPED",
            "$path-AssertFail-com.example.test-shared-lib-3.0.0 SKIPPED"
          )
        }
        assertThat(metadataRequests.get()).isEqualTo((build + 1) * 3)
      }

      // Only the recovered list changes when a new version outside the pass range appears.
      repository.publishVersions("com.example.test", "shared-lib", listOf("4.0.0"))
      val refreshed = run(*args, env = environment)
      assertThat(refreshed.output).contains("BUILD SUCCESSFUL").doesNotContain("Reusing configuration cache")
      for (module in listOf("demo", "other")) {
        assertThat(refreshed.output)
          .contains(":dd-java-agent:instrumentation:$module:muzzle-AssertFail-com.example.test-shared-lib-4.0.0 SKIPPED")
      }
    }
  }

  @Test
  fun `shared planning keeps module repositories separate`() {
    val empty = createMavenRepoFixture()
    val first = MavenRepoFixture(projectDir.resolve("first-repository"))
    val second = MavenRepoFixture(projectDir.resolve("second-repository"))
    first.publishVersions("com.example.test", "shared-lib", listOf("1.0.0"))
    second.publishVersions("com.example.test", "shared-lib", listOf("2.0.0"))
    fun script(url: String) = """
      plugins { id("java"); id("dd-trace-java.muzzle") }
      repositories { maven { url = uri("$url") } }
      muzzle {
        extraRepository("fixture", "$url")
        pass { group = "com.example.test"; module = "shared-lib"; versions = "[1.0,3.0)" }
      }
    """
    writeProject(script(first.repoUrl))
    addSubproject("dd-java-agent:instrumentation:other", script(second.repoUrl))
    writeNoopScanPlugin()

    val environment = mapOf("MAVEN_REPOSITORY_PROXY" to empty.repoUrl)
    val firstRun = run("muzzle", "--configuration-cache", "--rerun-tasks", env = environment)
    assertThat(firstRun.output).contains("BUILD SUCCESSFUL", "Configuration cache entry stored")
    val result = run("muzzle", "--configuration-cache", "--rerun-tasks", env = environment)

    assertThat(result.output).contains("BUILD SUCCESSFUL", "Reusing configuration cache")
    for ((module, version) in listOf("demo" to "1.0.0", "other" to "2.0.0")) {
      val prefix = ":dd-java-agent:instrumentation:$module:muzzle-AssertPass-com.example.test-shared-lib-"
      assertThat(result.task("$prefix$version")?.outcome).isEqualTo(SUCCESS)
      assertThat(result.tasks.filter { it.path.startsWith(prefix) }).hasSize(1)
    }
  }

  @Test
  fun `cached custom aggregate plans only selected modules and revalidates versions`() {
    val repository = createMavenRepoFixture()
    repository.publishVersions("com.example.test", "cache-lib", listOf("1.0.0"))
    writeProject(
      """
      plugins { id("java"); id("dd-trace-java.muzzle") }
      repositories { maven { url = uri("${repository.repoUrl}") } }
      muzzle {
        pass { group = "com.example.test"; module = "cache-lib"; versions = "[1.0,2.0)" }
      }
      """
    )
    addSubproject(
      "dd-java-agent:instrumentation:other",
      """
      plugins { id("java"); id("dd-trace-java.muzzle") }
      muzzle {
        pass { group = "does.not.exist"; module = "must-not-resolve"; versions = "[1.0,2.0)" }
      }
      """
    )
    writeRootProject(
      """
      tasks.register("verifyCompatibility") { dependsOn(":dd-java-agent:instrumentation:demo:muzzle") }
      """
    )
    writeNoopScanPlugin()
    val arguments = arrayOf("verifyCompatibility", "--configuration-cache", "--stacktrace")
    val environment = mapOf("MAVEN_REPOSITORY_PROXY" to repository.repoUrl)
    val first = run(*arguments, env = environment)
    assertThat(first.output).contains("BUILD SUCCESSFUL", "Configuration cache entry stored")
    assertThat(first.tasks).noneMatch { it.path.startsWith(":dd-java-agent:instrumentation:other:") }
    val second = run(*arguments, env = environment)
    assertThat(second.output).contains("BUILD SUCCESSFUL", "Reusing configuration cache")
    repository.publishVersions("com.example.test", "cache-lib", listOf("1.1.0"))
    val third = run(*arguments, env = environment)
    assertThat(third.output).contains("BUILD SUCCESSFUL").doesNotContain("Reusing configuration cache")
    assertThat(third.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-cache-lib-1.1.0")?.outcome).isEqualTo(SUCCESS)
    assertThat(third.tasks).noneMatch { it.path.startsWith(":dd-java-agent:instrumentation:other:") }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `cached graph is reused and replanned when a version is published`(largeRange: Boolean) {
    val repository = createMavenRepoFixture()
    val versions = if (largeRange) (0..30).flatMap { listOf("1.$it.0", "1.$it.1") } else listOf("1.0.0")
    repository.publishVersions("com.example.test", "cache-lib", versions)
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      repositories { maven { url = uri("${repository.repoUrl}") } }
      muzzle {
        pass {
          group = "com.example.test"
          module = "cache-lib"
          versions = "[1.0.0,2.0.0)"
        }
      }
      """
    )
    writeNoopScanPlugin()
    val arguments = arrayOf(":dd-java-agent:instrumentation:demo:muzzle", "--configuration-cache", "--stacktrace")
    val environment = mapOf("MAVEN_REPOSITORY_PROXY" to repository.repoUrl)
    val first = run(*arguments, env = environment)
    assertThat(first.output).contains("BUILD SUCCESSFUL", "Configuration cache entry stored")
    val second = run(*arguments, env = environment)
    assertThat(second.output).contains("BUILD SUCCESSFUL", "Reusing configuration cache")
    assertThat(second.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome).isEqualTo(SUCCESS)
    val published = if (largeRange) "1.31.0" else "1.1.0"
    repository.publishVersions("com.example.test", "cache-lib", listOf(published))
    val third = run(*arguments, env = environment)
    assertThat(third.output).contains("BUILD SUCCESSFUL").doesNotContain("Reusing configuration cache")
    assertThat(third.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-cache-lib-$published")?.outcome).isEqualTo(SUCCESS)
  }

  @Test
  fun `late main source sets are compiled and available to muzzle workers`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      muzzle { pass { coreJdk() } }
      tasks.named("muzzle").get()
      afterEvaluate { sourceSets.create("main_extra") }
      """
    )
    writeFile("dd-java-agent/instrumentation/demo/src/main_extra/resources/late.txt", "late source set")
    writeScanPlugin(
      """
      if (instrumentationClassLoader.getResource("late.txt") == null) {
        throw new IllegalStateException("Missing late main source set");
      }
      """
    )
    val result = run(":dd-java-agent:instrumentation:demo:muzzle", "--configuration-cache")
    assertThat(result.output).contains("BUILD SUCCESSFUL", "Configuration cache entry stored")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:processMain_extraResources")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome).isEqualTo(SUCCESS)
  }

  @ParameterizedTest
  @ValueSource(strings = ["muzzle", ":dd-java-agent:instrumentation:demo:muzzle", "runMuzzle", "verifyCompatibility"])
  fun `runs validation through different task entry points`(taskName: String) {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )

    // Add runMuzzle aggregator task at root level (like in dd-trace-java.ci-jobs.gradle.kts)
    writeRootProject(
      """
      tasks.register("runMuzzle") {
        dependsOn(":dd-java-agent:instrumentation:demo:muzzle")
      }
      tasks.register("verifyCompatibility") {
        dependsOn(":dd-java-agent:instrumentation:demo:muzzle")
      }
      """
    )

    writeNoopScanPlugin()

    val result = run(taskName, "--stacktrace")

    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome)
      .withFailMessage("Should execute validation through '$taskName'")
      .isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome)
      .withFailMessage("Should execute reporting through '$taskName'")
      .isEqualTo(SUCCESS)
  }

  @Test
  fun `muzzle with pass directive writes junit report`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      
      muzzle {
        pass {
          name = "expected-pass"
          coreJdk()
        }
      }
      """
    )
    writeScanPlugin(
      """
      if (!assertPass) {
        throw new IllegalStateException("unexpected fail assertion for " + muzzleDirective);
      }
      """
    )

    val buildResult = run(":dd-java-agent:instrumentation:demo:muzzle", "--stacktrace")
    assertThat(buildResult.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(buildResult.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(buildResult.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome).isEqualTo(SUCCESS)

    val reportFile = findSingleMuzzleJUnitReport()
    val report = parseXml(reportFile)
    val suite = report.documentElement
    assertThat(suite.tagName).isEqualTo("testsuite")
    assertThat(suite.getAttribute("name")).isEqualTo(":dd-java-agent:instrumentation:demo")
    assertThat(suite.getAttribute("tests")).isEqualTo("1")
    assertThat(suite.getAttribute("failures")).isEqualTo("0")

    val passCase = findTestCase(report, "muzzle-AssertPass-core-jdk")
    assertThat(passCase.getAttribute("file")).isEqualTo("dd-java-agent/instrumentation/demo")
    assertThat(passCase.getElementsByTagName("failure").length).isEqualTo(0)
  }

  @Test
  fun `muzzle without directives writes default junit report`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      """
    )
    writeScanPlugin(
      """
      if (!assertPass) {
        throw new IllegalStateException("unexpected fail assertion for " + muzzleDirective);
      }
      """
    )

    val result = run(":dd-java-agent:instrumentation:demo:muzzle", "--stacktrace")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)

    val reportFile = findSingleMuzzleJUnitReport()
    val report = parseXml(reportFile)
    val suite = report.documentElement
    assertThat(suite.getAttribute("name")).isEqualTo(":dd-java-agent:instrumentation:demo")
    assertThat(suite.getAttribute("tests")).isEqualTo("1")
    assertThat(suite.getAttribute("failures")).isEqualTo("0")

    val defaultCase = findTestCase(report, "muzzle")
    assertThat(defaultCase.getElementsByTagName("failure").length).isEqualTo(0)
  }

  @Test
  fun `non muzzle invocation does not register muzzle end task`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      
      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )

    val buildResult = run(":dd-java-agent:instrumentation:demo:tasks", "--all")

    assertThat(buildResult.output).doesNotContain("muzzle-end")
  }

  @Test
  fun `muzzle plugin wires bootstrap and tooling project classpaths`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      """
    )

    val bootstrapDependencies = run(
      ":dd-java-agent:instrumentation:demo:dependencies",
      "--configuration",
      "muzzleBootstrap"
    )
    assertThat(bootstrapDependencies.output).contains(":dd-java-agent:agent-bootstrap")

    val toolingDependencies = run(
      ":dd-java-agent:instrumentation:demo:dependencies",
      "--configuration",
      "muzzleTooling"
    )
    assertThat(toolingDependencies.output).contains(":dd-java-agent:agent-tooling")
  }

  @Test
  fun `muzzle executes exactly planned core-jdk tasks and writes task results`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }
      
      muzzle {
        pass { coreJdk() }
        fail { coreJdk() }
      }
      """
    )
    writeScanPlugin(
      """
      // pass
      """
    )

    val result = run(":dd-java-agent:instrumentation:demo:muzzle", "--stacktrace")
    val muzzleTaskPath = ":dd-java-agent:instrumentation:demo:muzzle"
    val passDirectiveTaskPath = ":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk"
    val failDirectiveTaskPath = ":dd-java-agent:instrumentation:demo:muzzle-AssertFail-core-jdk"
    val endTaskPath = ":dd-java-agent:instrumentation:demo:muzzle-end"

    assertThat(result.task(muzzleTaskPath)?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(passDirectiveTaskPath)?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(failDirectiveTaskPath)?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(endTaskPath)?.outcome).isEqualTo(SUCCESS)

    val muzzleChainInOrder = result.tasks
      .map { it.path }
      .filter {
        it == muzzleTaskPath ||
          it == passDirectiveTaskPath ||
          it == failDirectiveTaskPath ||
          it == endTaskPath
      }
    assertThat(muzzleChainInOrder)
      .containsExactly(muzzleTaskPath, passDirectiveTaskPath, failDirectiveTaskPath, endTaskPath)

    val passDirectiveResult = resultFile("muzzle-AssertPass-core-jdk")
    val failDirectiveResult = resultFile("muzzle-AssertFail-core-jdk")
    assertThat(passDirectiveResult).isRegularFile()
    assertThat(failDirectiveResult).isRegularFile()
    assertThat(passDirectiveResult.readText()).isEqualTo("PASSING")
    assertThat(failDirectiveResult.readText()).isEqualTo("PASSING")
  }

  @Test
  fun `artifact directive resolves multiple versions from version range`() {
    val mavenRepoFixture = createMavenRepoFixture()

    mavenRepoFixture.publishVersions(
      group = "com.example.test",
      module = "demo-lib",
      versions = listOf("1.0.0", "1.1.0", "1.2.0", "2.0.0")
    )
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      // Gradle repositories for artifact download
      repositories {
        maven {
          url = uri("${mavenRepoFixture.repoUrl}")
          metadataSources {
            mavenPom()
            artifact()
            // Disable checksum validation for fake repo
          }
        }
      }

      muzzle {
        pass {
          group = "com.example.test"
          module = "demo-lib"
          versions = "[1.0.0,2.0.0)"  // Should resolve 1.0.0, 1.1.0, 1.2.0 but NOT 2.0.0
        }
      }
      """
    )
    writeNoopScanPlugin()

    // Leveraging MAVEN_REPOSITORY_PROXY to point to our fake repo over maven central
    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace",
      env = mapOf("MAVEN_REPOSITORY_PROXY" to mavenRepoFixture.repoUrl)
    )

    assertThat(result.output)
      .withFailMessage("Build should succeed. Output:\n${result.output.take(3000)}")
      .contains("BUILD SUCCESSFUL")

    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome).isEqualTo(SUCCESS)

    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-demo-lib-1.0.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-demo-lib-1.1.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-demo-lib-1.2.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-demo-lib-2.0.0")?.outcome)
      .withFailMessage("Should not check against test-demo-lib:2.0.0")
      .isNull()

    val reportFile = findSingleMuzzleJUnitReport()
    val report = parseXml(reportFile)
    val suite = report.documentElement
    val testCount = suite.getAttribute("tests").toInt()
    assertThat(testCount)
      .withFailMessage("Should have at least 3 tests for 3 versions, got $testCount")
      .isGreaterThanOrEqualTo(3)
    assertThat(suite.getAttribute("failures")).withFailMessage("Should have no failures").isEqualTo("0")

    val testCases = (0 until report.getElementsByTagName("testcase").length)
      .map { report.getElementsByTagName("testcase").item(it) as org.w3c.dom.Element }
      .map { it.getAttribute("name") }
    assertThat(testCases).withFailMessage("Should have test case for demo-lib-1.0.0. Found: ${testCases.take(5)}")
      .anySatisfy { assertThat(it).contains("demo-lib-1.0.0") }
  }

  @Test
  fun `named directive is passed to scan plugin`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        pass {
          name = "my-custom-check"
          coreJdk()
        }
      }
      """
    )

    // The real MuzzleVersionScanPlugin uses the directive name to filter InstrumenterModules
    writeScanPlugin(
      """
      if (!"my-custom-check".equals(muzzleDirective)) {
        throw new IllegalStateException(
          "Expected muzzleDirective to be 'my-custom-check', but got: '" + muzzleDirective + "'"
        );
      }

      System.out.println("Directive name passed correctly: " + muzzleDirective);
      """
    )

    val result = run(":dd-java-agent:instrumentation:demo:muzzle", "--stacktrace")

    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.output).withFailMessage("Should confirm 'my-custom-check' was passed to scan plugin")
      .contains("Directive name passed correctly: my-custom-check")
  }

  @Test
  fun `non-existent artifact fails with clear error message`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        pass {
          group = "com.example.nonexistent"
          module = "does-not-exist"
          versions = "[1.0.0,2.0.0)"
        }
      }
      """
    )
    writeNoopScanPlugin()

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace",
      env = mapOf("MAVEN_REPOSITORY_PROXY" to "https://repo1.maven.org/maven2/")
    )

    assertThat(result.output).withFailMessage("Build should fail for non-existent artifact").contains("BUILD FAILED")
    assertThat(result.output).withFailMessage("Should have error message about resolution failure")
      .containsAnyOf(
        "version range resolution failed",
        "Could not resolve",
        "not found",
        "Failed to resolve"
      )
  }

  @Test
  fun `pass directive that fails validation causes build failure`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )

    // Real implementation throws RuntimeException when !passed && assertPass (line 70 of MuzzleVersionScanPlugin)
    writeScanPlugin(
      """
      if (assertPass) {
        System.err.println("FAILED MUZZLE VALIDATION: mismatches:");
        System.err.println("-- missing class Foo");
        throw new RuntimeException("Instrumentation failed Muzzle validation");
      }
      """
    )

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace"
    )

    assertThat(result.output).withFailMessage("Build should fail when pass directive fails validation")
      .contains("BUILD FAILED")
    assertThat(result.output).withFailMessage("Should contain error message from scan plugin")
      .containsAnyOf("Muzzle validation failed", "Instrumentation failed")
  }

  @Test
  fun `fail directive that passes validation causes build failure`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        fail {
          coreJdk()
        }
      }
      """
    )

    // Scan plugin simulates successful validation when it should fail
    // Real MuzzleVersionScanPlugin throws RuntimeException when passed && !assertPass
    writeScanPlugin(
      """
      if (!assertPass) {
        System.err.println("MUZZLE PASSED BUT FAILURE WAS EXPECTED");
        throw new RuntimeException("Instrumentation unexpectedly passed Muzzle validation");
      }
      """
    )

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace"
    )

    // Expected behavior: build should fail when fail directive unexpectedly passes
    assertThat(result.output)
      .withFailMessage("Build should fail when fail directive unexpectedly passes")
      .contains("BUILD FAILED")
    assertThat(result.output).withFailMessage("Should indicate that fail directive passed when it shouldn't have")
      .containsAnyOf("unexpectedly passed", "FAILURE WAS EXPECTED")
  }

  @Test
  fun `additional dependencies are added to muzzle test classpath`() {
    val mavenRepoFixture = createMavenRepoFixture()

    // Create a fake Maven repo with a fake additional dependency
    // The JAR will automatically include standard Maven metadata
    mavenRepoFixture.publishVersions(
      group = "com.example.extra",
      module = "extra-lib",
      versions = listOf("1.0.0")
    )
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      repositories {
        maven {
          url = uri("${mavenRepoFixture.repoUrl}")
          metadataSources {
            mavenPom()
            artifact()
          }
        }
      }

      muzzle {
        pass {
          coreJdk()
          extraDependency("com.example.extra:extra-lib:1.0.0")
        }
      }
      """
    )

    // Scan plugin verifies that the additional dependency JAR is in the classpath
    writeScanPlugin(
      """
      java.io.InputStream resource = testApplicationClassLoader.getResourceAsStream("META-INF/maven/com.example.extra/extra-lib/pom.properties");
      if (resource != null) {
        try {
          resource.close();
        } catch (java.io.IOException e) {
          // Ignore
        }
        System.out.println("Additional dependency (extra-lib) found in test classpath");
      } else {
        throw new RuntimeException("Additional dependency (extra-lib) not found in test classpath");
      }
      """
    )

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace",
      env = mapOf("MAVEN_REPOSITORY_PROXY" to mavenRepoFixture.repoUrl)
    )

    assertThat(result.output)
      .withFailMessage("Build should succeed. Output:\n${result.output.take(2000)}")
      .contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-core-jdk")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.output).withFailMessage("Additional dependency should be loadable from test classpath")
      .contains("Additional dependency (extra-lib) found in test classpath")
  }

  @Test
  fun `excluded dependencies are removed from muzzle test classpath`() {
    val mavenRepoFixture = createMavenRepoFixture()

    // Create a fake repo with an artifact that has transitive dependencies
    mavenRepoFixture.publishVersions(
      group = "com.example.test",
      module = "with-transitive",
      versions = listOf("1.0.0")
    )
    // Publish the transitive dependency too, so the test still discriminates: without the
    // exclusion guava resolves and lands on the classpath, and the scan plugin below fails.
    // (Resolving it from the real Maven Central would defeat routing everything through the proxy.)
    mavenRepoFixture.publishVersions(
      group = "com.google.guava",
      module = "guava",
      versions = listOf("31.0-jre")
    )

    // Manually create a POM with a transitive dependency
    // Write into MavenRepoFixture's repoDir, not GradleFixture's projectDir.
    val pomFile = mavenRepoFixture.repoDir.resolve("com/example/test/with-transitive/1.0.0/with-transitive-1.0.0.pom")
    pomFile.writeText(
      """
      <project xmlns="http://maven.apache.org/POM/4.0.0">
        <modelVersion>4.0.0</modelVersion>
        <groupId>com.example.test</groupId>
        <artifactId>with-transitive</artifactId>
        <version>1.0.0</version>
        <dependencies>
          <dependency>
            <groupId>com.google.guava</groupId>
            <artifactId>guava</artifactId>
            <version>31.0-jre</version>
          </dependency>
        </dependencies>
      </project>
      """.trimIndent()
    )

    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      repositories {
        maven {
          url = uri("${mavenRepoFixture.repoUrl}")
          metadataSources {
            mavenPom()
            artifact()
          }
        }
      }

      muzzle {
        pass {
          group = "com.example.test"
          module = "with-transitive"
          versions = "1.0.0"
          excludeDependency("com.google.guava:guava")
        }
      }
      """
    )

    // Scan plugin verifies that guava is NOT in the classpath (it was excluded).
    // The fixture jar carries no guava classes, so probe the Maven descriptor every
    // MavenRepoFixture artifact embeds instead of loading a class.
    writeScanPlugin(
      """
      if (testApplicationClassLoader.getResource("META-INF/maven/com.google.guava/guava/pom.properties") != null) {
        throw new RuntimeException("Unexpected excluded dependency (guava) SHOULD NOT be in test classpath but was found");
      }
      System.out.println("Excluded dependency (guava) correctly not in test classpath");
      """
    )

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace",
      env = mapOf("MAVEN_REPOSITORY_PROXY" to mavenRepoFixture.repoUrl)
    )

    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-AssertPass-com.example.test-with-transitive-1.0.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.output).withFailMessage("Excluded dependency should not be loadable from test classpath")
      .contains("Excluded dependency (guava) correctly not in test classpath")
  }

  @Test
  fun `java plugin applied after muzzle plugin`() {
    writeProject(
      """
      plugins {
        id("dd-trace-java.muzzle")
      }
      
      // applied after muzzle plugin
      apply(plugin = "java")

      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )
    writeNoopScanPlugin()

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace"
    )

    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome).isEqualTo(SUCCESS)
  }

  @Test
  fun `java plugin applied before muzzle plugin`() {
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle") apply false  // Declared but not applied
      }

      // Apply muzzle plugin after java using imperative syntax
      apply(plugin = "dd-trace-java.muzzle")

      extensions.configure<datadog.gradle.plugin.muzzle.MuzzleExtension>("muzzle") {
        pass {
          coreJdk()
        }
      }
      """
    )
    writeNoopScanPlugin()

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      "--stacktrace"
    )

    assertThat(result.output).contains("BUILD SUCCESSFUL")
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task(":dd-java-agent:instrumentation:demo:muzzle-end")?.outcome).isEqualTo(SUCCESS)
  }

  @Test
  fun `plugin behavior without java plugin should no-op`() {
    writeProject(
      """
      plugins {
        id("dd-trace-java.muzzle")
        // NO java plugin applied
      }

      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )
    writeNoopScanPlugin()

    val result = run(
      ":dd-java-agent:instrumentation:demo:tasks",
      "--all"
    )

    assertThat(result.output)
      .withFailMessage("Should not create muzzle tasks without java plugin")
      .doesNotContain("muzzle")
  }

  @Test
  fun `missing dd-java-agent projects error handling`() {
    // Create a minimal settings.gradle.kts without the dd-java-agent structure
    writeSettings(
      """
      rootProject.name = "muzzle-test"
      include(":instrumentation:demo")
      """
    )

    addSubproject(
      "instrumentation:demo",
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      muzzle {
        pass {
          coreJdk()
        }
      }
      """
    )

    // No need to create MuzzleVersionScanPlugin - the error happens during configuration
    // phase before any task execution, so the scan plugin is never invoked

    val result = run(
      ":instrumentation:demo:tasks",
      "--stacktrace"
    )

    assertThat(result.output).withFailMessage("Should fail with clear error about missing dd-java-agent projects")
      .containsAnyOf(
        "BUILD FAILED",
        ":dd-java-agent:agent-bootstrap project not found",
        ":dd-java-agent:agent-tooling project not found"
      )
  }

  @ParameterizedTest
  @ValueSource(strings = ["--no-configuration-cache", "--configuration-cache"])
  fun `assertInverse creates pass and fail tasks for in-range and out-of-range versions`(cacheFlag: String) {
    val mavenRepoFixture = createMavenRepoFixture()

    mavenRepoFixture.publishVersions(
      group = "com.example.test",
      module = "inverse-lib",
      versions = listOf("1.0.0", "2.0.0", "3.0.0", "4.0.0")
    )
    writeProject(
      """
      plugins {
        id("java")
        id("dd-trace-java.muzzle")
      }

      // Gradle repositories for artifact download
      repositories {
        maven {
          url = uri("${mavenRepoFixture.repoUrl}")
          metadataSources {
            mavenPom()
            artifact()
          }
        }
      }

      muzzle {
        pass {
          group = "com.example.test"
          module = "inverse-lib"
          versions = "[2.0.0,3.0.0]"
          assertInverse = true
        }
      }
      """
    )
    writeScanPlugin(
      """
      System.out.println("MUZZLE_CHECK assertPass=" + assertPass);
      """
    )

    val result = run(
      ":dd-java-agent:instrumentation:demo:muzzle",
      cacheFlag,
      "--stacktrace",
      env = mapOf("MAVEN_REPOSITORY_PROXY" to mavenRepoFixture.repoUrl)
    )

    assertThat(result.output)
      .withFailMessage("Build should succeed. Output:\n${result.output.take(3000)}")
      .contains("BUILD SUCCESSFUL")

    val modulePrefix = ":dd-java-agent:instrumentation:demo"
    assertThat(result.task("$modulePrefix:muzzle")?.outcome).isEqualTo(SUCCESS)
    assertThat(result.task("$modulePrefix:muzzle-end")?.outcome).isEqualTo(SUCCESS)

    // In-range versions — assertPass=true
    assertThat(result.task("$modulePrefix:muzzle-AssertPass-com.example.test-inverse-lib-2.0.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.task("$modulePrefix:muzzle-AssertPass-com.example.test-inverse-lib-3.0.0")?.outcome)
      .isEqualTo(SUCCESS)

    // Out-of-range versions (inverse) — assertPass=false
    assertThat(result.task("$modulePrefix:muzzle-AssertFail-com.example.test-inverse-lib-1.0.0")?.outcome)
      .isEqualTo(SUCCESS)
    assertThat(result.task("$modulePrefix:muzzle-AssertFail-com.example.test-inverse-lib-4.0.0")?.outcome)
      .isEqualTo(SUCCESS)

    assertThat(result.output)
      .withFailMessage("Should log assertPass=true for in-range versions")
      .contains("MUZZLE_CHECK assertPass=true")
    assertThat(result.output)
      .withFailMessage("Should log assertPass=false for out-of-range (inverse) versions")
      .contains("MUZZLE_CHECK assertPass=false")

    // Verify JUnit report contains all 4 test cases with no failures
    val reportFile = findSingleMuzzleJUnitReport()
    val report = parseXml(reportFile)
    val suite = report.documentElement
    assertThat(suite.getAttribute("tests"))
      .withFailMessage("Should have 4 test cases (2 pass + 2 inverse fail)")
      .isEqualTo("4")
    assertThat(suite.getAttribute("failures")).withFailMessage("Should have no failures").isEqualTo("0")

    findTestCase(report, "muzzle-AssertPass-com.example.test-inverse-lib-2.0.0")
    findTestCase(report, "muzzle-AssertPass-com.example.test-inverse-lib-3.0.0")
    findTestCase(report, "muzzle-AssertFail-com.example.test-inverse-lib-1.0.0")
    findTestCase(report, "muzzle-AssertFail-com.example.test-inverse-lib-4.0.0")
  }

  private fun findTestCase(document: org.w3c.dom.Document, name: String): org.w3c.dom.Element = (0 until document.getElementsByTagName("testcase").length)
    .map { document.getElementsByTagName("testcase").item(it) as org.w3c.dom.Element }
    .first { it.getAttribute("name") == name }
}
