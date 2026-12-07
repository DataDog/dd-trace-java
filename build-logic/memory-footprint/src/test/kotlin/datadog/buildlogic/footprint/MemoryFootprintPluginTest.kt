package datadog.buildlogic.footprint

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome.SUCCESS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

class MemoryFootprintPluginTest {
  @TempDir lateinit var directory: File

  @Test
  fun `assembly builds the packaged runner and fixtures unless a capture is imported`() {
    write(
      "settings.gradle.kts",
      """
      include("agent", "fixtures", "fixture", "plain")
      includeBuild("runner") { name = "footprint-companion" }
      """,
    )
    write(
      "agent/build.gradle.kts",
      """
      plugins { id("dd-trace-java.memory-footprint") }
      val agentBinary = tasks.register<Jar>("agentBinary")
      memoryFootprint {
        agentJar.set(agentBinary.flatMap { it.archiveFile })
        javaLauncher.set(the<JavaToolchainService>().launcherFor {})
      }
      dependencies {
        "memoryFootprintFixtures"(project(":fixtures"))
      }
      """,
    )
    write("runner/settings.gradle.kts", "rootProject.name = \"memory-footprint-runner\"")
    write(
      "runner/build.gradle.kts",
      """
      plugins { java }
      group = "com.datadoghq"
      version = "1.0"
      val heapAnalysis = sourceSets.create("heapAnalysis")
      java.registerFeature("heapAnalysis") { usingSourceSet(heapAnalysis) }
      """,
    )
    write(
      "fixtures/build.gradle.kts",
      """
      plugins { java }
      dependencies {
        implementation(project(":fixture"))
        implementation(project(":plain"))
      }
      """,
    )
    write("plain/build.gradle.kts", "plugins { java }")
    write(
      "runner/src/main/java/datadog/footprint/Footprint.java",
      """
      package datadog.footprint;

      import java.nio.file.Files;
      import java.nio.file.Path;
      import java.util.jar.JarFile;

      public class Footprint {
        public static void main(String[] args) throws Exception {
          Path runner = Path.of(Footprint.class.getProtectionDomain().getCodeSource().getLocation().toURI());
          if (!Files.isRegularFile(runner)) {
            throw new IllegalStateException("Expected a packaged runner");
          }
          if (args[0].equals("capture-reference")) {
            if (!Path.of(args[1]).equals(Path.of("capture.json").toAbsolutePath())
                || !Files.isRegularFile(Path.of(args[1]))
                || !Files.isRegularFile(Path.of(System.getenv("FOOTPRINT_AGENT_JAR")))) {
              throw new IllegalStateException("Expected capture inputs in "
                  + Path.of("").toAbsolutePath() + ", received " + java.util.Arrays.toString(args));
            }
            try (JarFile fixture = new JarFile(System.getenv("FOOTPRINT_FIXTURE_JARS"))) {
              var metadata = fixture.getManifest().getMainAttributes();
              if (!":fixture".equals(metadata.getValue("Footprint-Module"))
                  || !"example,example-helper".equals(metadata.getValue("Footprint-Integrations"))
                  || !"example:library:1.0".equals(metadata.getValue("Footprint-Dependencies"))
                  || fixture.getJarEntry("example/Fixture.class") == null) {
                throw new IllegalStateException("Expected a packaged instrumentation fixture");
              }
            }
            Path run = Files.createDirectories(Path.of(args[2]));
            Files.writeString(run.resolve("measurements"), "captured");
          } else if (args[0].equals("assemble")) {
            Path output = Path.of(args[2]);
            Files.createDirectories(output.getParent());
            Files.copy(Path.of(args[3]).resolve("measurements"), output,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
          } else {
            throw new IllegalArgumentException(args[0]);
          }
        }
      }
      """,
    )
    write(
      "runner/src/heapAnalysis/java/datadog/footprint/FootprintHeap.java",
      """
      package datadog.footprint;

      import java.nio.file.Files;
      import java.nio.file.Path;

      public class FootprintHeap {
        public static void main(String[] args) throws Exception {
          Path analyser = Path.of(FootprintHeap.class.getProtectionDomain().getCodeSource().getLocation().toURI());
          if (!Files.isRegularFile(analyser) || FootprintHeap.class.getResource("Footprint.class") != null) {
            throw new IllegalStateException("Expected an isolated analyser JAR");
          }
          Files.writeString(Path.of(args[0], "analysis"), "analysed");
        }
      }
      """,
    )
    write(
      "fixture/build.gradle",
      """
      plugins { id 'dd-trace-java.memory-footprint-fixture' }
      repositories { maven { url = uri('../repo') } }
      memoryFootprintFixture {
        integrationIds.addAll('example', 'example-helper')
      }
      dependencies { memoryFootprintCompileOnly 'example:library:1.0' }
      """,
    )
    write(
      "repo/example/library/1.0/library-1.0.pom",
      """
      <project>
        <modelVersion>4.0.0</modelVersion>
        <groupId>example</groupId>
        <artifactId>library</artifactId>
        <version>1.0</version>
        <packaging>pom</packaging>
      </project>
      """,
    )
    write(
      "fixture/src/memoryFootprint/java/example/Fixture.java",
      "package example; public class Fixture {}",
    )
    write("capture.json", "{}")
    write("imported/measurements", "imported")
    val siteAssets = setOf("index.html", "calculator.css", "calculator.js", "model.js")
    write("agent/build/memory-footprint/runs/raw.hprof", "raw capture")
    write("agent/build/reports/memory-footprint/site/stale.html", "stale output")

    val analysed = runner("-PmemoryFootprintIdleRun=imported", ":agent:analyseMemoryFootprintIdleHeap").build()
    assertEquals(SUCCESS, analysed.task(":agent:analyseMemoryFootprintIdleHeap")?.outcome)
    assertNull(analysed.task(":footprint-companion:jar"))
    assertEquals("analysed", directory.resolve("imported/analysis").readText())

    val capture = runner("-PmemoryFootprintReferenceConfig=capture.json").build()
    assertEquals(SUCCESS, capture.task(":agent:agentBinary")?.outcome)
    assertEquals(SUCCESS, capture.task(":footprint-companion:jar")?.outcome)
    assertEquals(SUCCESS, capture.task(":fixture:memoryFootprintFixtureJar")?.outcome)
    assertEquals(SUCCESS, capture.task(":agent:captureMemoryFootprintReference")?.outcome)
    val catalogue = directory.resolve("agent/build/reports/memory-footprint/catalogue.json")
    assertEquals("captured", catalogue.readText())
    assertEquals("captured", directory.resolve("agent/build/memory-footprint/runs/reference/measurements").readText())

    val imported = runner("-PmemoryFootprintReferenceRun=imported", ":agent:archiveMemoryFootprintSite").build()
    assertNull(imported.task(":fixture:memoryFootprintFixtureJar"))
    assertNull(imported.task(":agent:captureMemoryFootprintReference"))
    assertEquals("imported", catalogue.readText())
    assertEquals("imported", catalogue.parentFile.resolve("site/catalogue.json").readText())
    ZipFile(catalogue.parentFile.resolve("memory-footprint-site.zip")).use { archive ->
      assertEquals(siteAssets + "catalogue.json", archive.entries().asSequence().map { it.name }.toSet())
      siteAssets.forEach { name ->
        val embedded = checkNotNull(PrepareMemoryFootprintSiteTask::class.java.getResource("site/$name")).readText()
        val archived = archive.getInputStream(archive.getEntry(name)).bufferedReader().use { it.readText() }
        assertEquals(embedded, archived)
      }
      val archivedCatalogue = archive.getInputStream(archive.getEntry("catalogue.json"))
      assertEquals("imported", archivedCatalogue.bufferedReader().use { it.readText() })
    }
  }

  private fun runner(
    property: String,
    task: String = ":agent:assembleMemoryFootprintCatalogue",
  ): GradleRunner = GradleRunner.create().withProjectDir(directory).withPluginClasspath()
    .withArguments(task, property, "--configuration-cache", "--stacktrace")

  private fun write(path: String, contents: String) {
    val file = directory.resolve(path)
    file.parentFile.mkdirs()
    file.writeText(contents.trimIndent())
  }
}
