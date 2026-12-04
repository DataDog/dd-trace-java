import datadog.gradle.plugin.ci.CHANGED_FILES_BY_PROJECT
import datadog.gradle.plugin.ci.registerTestSharding
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.nio.file.FileSystems

/*
 * This plugin defines a set of tasks to be used in CI.
 *
 * These aggregate tasks support partitioning (to parallelize jobs) with
 * `-Pslot=x/y`, and limiting tasks to those affected by git changes with
 * `-PgitBaseRef`.
 */

if (project != rootProject) {
  logger.error("This plugin has been applied on a non-root project: ${project.path}")
}

private val testSharding = registerTestSharding().also { sharding ->
  allprojects {
    // Deferred callbacks, so they see plugins whichever order they are applied in.
    pluginManager.withPlugin("jacoco") { sharding.jacocoProjects.add(path) }
    pluginManager.withPlugin("dd-trace-java.testcontainers") { sharding.testcontainersProjects.add(path) }
  }
  sharding.slot?.let { slot ->
    // Scheduled root aggregates place tests via stratified round-robin; direct invocations use the project hash slot.
    val hasScheduledAggregate = sharding.hasScheduledAggregate
    val selectedTests = sharding.selectedTests
    allprojects {
      val inHashSlot = slot.slotFor(path) == slot.selected
      tasks.withType<Test>().configureEach {
        val testPath = path
        onlyIf("Project or test suite is in selected slot") {
          if (hasScheduledAggregate.get()) {
            testPath in selectedTests.get()
          } else {
            inHashSlot
          }
        }
      }
    }
  }
}

fun relativeToGitRoot(f: File): File = rootProject.projectDir.toPath().relativize(f.absoluteFile.toPath()).toFile()

/** Returns whether a file path, relative to the root project, matches any of the given glob patterns. */
fun pathMatcher(vararg globs: String): (File) -> Boolean {
  val matchers = globs.map { FileSystems.getDefault().getPathMatcher("glob:$it") }
  return { file -> matchers.any { it.matches(relativeToGitRoot(file).toPath()) } }
}

fun getChangedFiles(baseRef: String, newRef: String): List<File> {
  val diff = providers.exec {
    // List both paths of a renamed file, so that the project it moved out of is affected too
    commandLine("git", "diff", "--name-only", "--no-renames", "$baseRef...$newRef")
    workingDir = rootProject.projectDir
    isIgnoreExitValue = true
  }
  require(diff.result.get().exitValue == 0) { "git diff command failed, stderr: ${diff.standardError.asText.get()}" }

  val out = diff.standardOutput.asText.get().trim()
  if (out.isEmpty()) {
    return emptyList()
  }

  logger.debug("git diff output: $out")
  return out.split("\n").map { File(rootProject.projectDir, it.trim()) }
}

// Initialize git change tracking
rootProject.extra.set("useGitChanges", false)

val gitBaseRefProvider = rootProject.providers.gradleProperty("gitBaseRef")
if (gitBaseRefProvider.isPresent) {
  val baseRef = gitBaseRefProvider.get()
  val newRef = rootProject.providers.gradleProperty("gitNewRef").orElse("HEAD").get()

  val changedFiles = getChangedFiles(baseRef, newRef)
  rootProject.extra.set("changedFiles", changedFiles)
  rootProject.extra.set("useGitChanges", true)

  // Match paths rather than file trees: a deleted or renamed file no longer exists and would match no tree
  val isIgnored = pathMatcher(
    ".gitignore", ".editorconfig",
    "*.md", "**/*.md",
    "gradlew", "gradlew.bat", "mvnw", "mvnw.cmd",
    "NOTICE",
    "static-analysis.datadog.yml",
    ".github/**", ".claude/**", ".agents/**", "docs/**",
  )

  changedFiles.forEach { f ->
    if (isIgnored(f)) {
      logger.warn("Ignoring changed file: ${relativeToGitRoot(f)}")
    }
  }

  val filteredChangedFiles = changedFiles.filter { !isIgnored(it) }
  rootProject.extra.set("changedFiles", filteredChangedFiles)

  val hasGlobalEffect = pathMatcher(".gitlab/**", "build.gradle", "gradle/**")

  for (f in filteredChangedFiles) {
    if (hasGlobalEffect(f)) {
      logger.warn("Global effect change: ${relativeToGitRoot(f)} (no tasks will be skipped)")
      rootProject.extra.set("useGitChanges", false)
      break
    }
  }

  if (rootProject.extra.get("useGitChanges") as Boolean) {
    logger.warn("Git change tracking is enabled: $baseRef...$newRef")

    val projects = subprojects.sortedByDescending { it.projectDir.path.length }
    val changedFilesByProject = mutableMapOf<Project, MutableList<File>>()

    for (f in filteredChangedFiles) {
      val p = projects.find { f.toString().startsWith(it.projectDir.path + "/") }
      if (p == null) {
        logger.warn("Changed file: ${relativeToGitRoot(f)} at root project (no task will be skipped)")
        rootProject.extra.set("useGitChanges", false)
        break
      }

      logger.warn("Changed file: ${relativeToGitRoot(f)} in project ${p.path}")
      changedFilesByProject.computeIfAbsent(p) { mutableListOf() }.add(f)
    }

    // Source sets are only known once every project is configured: the aggregate tasks map these files to tasks.
    rootProject.extra.set(CHANGED_FILES_BY_PROJECT, changedFilesByProject)
  }
}

tasks.register("runMuzzle") {
  val muzzleSubprojects = subprojects
    .filter { p -> p.plugins.hasPlugin("java") && p.plugins.hasPlugin("dd-trace-java.muzzle") }
    .sortedBy { it.path }
  val selected = testSharding.slot?.let { slot ->
    muzzleSubprojects.filterIndexed { index, p -> slot.selectsIndex(index, "Muzzle project ${p.path}") }
  } ?: muzzleSubprojects
  dependsOn(selected.map { p -> "${p.path}:muzzle" })
}
