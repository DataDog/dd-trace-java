package datadog.gradle.plugin.version

import datadog.gradle.plugin.version.TracerVersionPlugin.TracerVersionExtension
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Tests [BranchFirstVersioning] against real git repositories, in the branch-first release
 * process where `release/vX.Y.x` is cut from master before `vX.Y.0` is tagged on the release
 * branch.
 */
class BranchFirstVersioningIntegrationTest : VersionPluginsFixture() {
  @TempDir
  lateinit var originDir: File

  @TempDir
  lateinit var gradleProjectDir: File

  private val warnings = mutableListOf<String>()

  @Test
  fun `should build first release candidate at recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()

    assertVersion("1.69.0-rc.0", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should count release branch commits since recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should not count master commits after recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(3)

    assertVersion("1.69.0-rc.1", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should ignore missing master with recorded release cut`() {
    // The repository default branch is main, and there is no origin
    initRepo()
    exec("git", "tag", "v1.68.0", "-m", "")
    commit("main-commit")
    val cut = cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should ignore stale local master with recorded release cut`() {
    initMasterRepo()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    // The local master branch was not updated before the release branch was cut
    exec("git", "branch", "-f", "master", "v1.68.0")

    assertVersion("1.69.0-rc.1", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should count from recorded release cut with master merged into release branch`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(2)
    exec("git", "merge", "--no-edit", "origin/master")
    commit("fix")

    // The pin, merge and fix commits
    assertVersion("1.69.0-rc.3", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should build release candidate in GitLab detached HEAD before line tag`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "switch", "--detach")

    // The plugin resolves the detached HEAD branch from CI_COMMIT_BRANCH
    assertVersion("1.69.0-rc.1", branch = "release/v1.69.x", env = mapOf("GITLAB_CI" to "true"), releaseCut = cut)
  }

  @Test
  fun `should not warn on release branch with another branch merged into it`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "switch", "-c", "fix")
    commit("fix")
    exec("git", "switch", "release/v1.69.x")
    exec("git", "merge", "--no-ff", "--no-edit", "fix")

    // The pin and merge commits
    assertVersion("1.69.0-rc.2", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should warn and fall back to master merge base when recorded release cut is not on branch history`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(1)

    assertVersion("1.69.0-rc.1", releaseCut = gitOutput("rev-parse", "origin/master"))
    assertThat(warnings).singleElement().asString()
      .startsWith("The recorded release cut ${gitOutput("rev-parse", "origin/master")} (tracerVersion.releaseCut)")
      .contains("not on the first-parent history of release/v1.69.x")
  }

  @Test
  fun `should warn and fall back to master merge base when recorded release cut is unknown`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1", releaseCut = "0123456789abcdef0123456789abcdef01234567")
    assertThat(warnings).singleElement().asString().startsWith("The recorded release cut 0123456789abcdef")
  }

  @Test
  fun `should warn and fall back to master merge base without recorded release cut`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(3)

    assertVersion("1.69.0-rc.1")
    assertThat(warnings).singleElement().asString().startsWith("No release cut is recorded (tracerVersion.releaseCut)")
  }

  @Test
  fun `should prefer origin master over stale local master without recorded release cut`() {
    initMasterWithOrigin()
    repeat(2) { commit("master-before-cut-$it") }
    exec("git", "push", "origin", "master")
    exec("git", "fetch", "origin")
    cutReleaseBranch()
    commit("pin-system-tests")
    // The local master branch was not updated before the release branch was cut
    exec("git", "branch", "-f", "master", "v1.68.0")

    assertVersion("1.69.0-rc.1")
  }

  @Test
  fun `should use local master without origin nor recorded release cut`() {
    initMasterRepo()
    cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1")
  }

  @Test
  fun `should count commits since last tag and warn without master ref nor recorded release cut`() {
    // The repository default branch is main, and there is no origin
    initRepo()
    exec("git", "tag", "v1.68.0", "-m", "")
    commit("main-commit")
    cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.2")
    assertThat(warnings).satisfiesExactly(
      { assertThat(it).startsWith("No release cut is recorded") },
      { assertThat(it).startsWith("Master is missing from the git clone") },
    )
  }

  @Test
  fun `should warn about corrupted release branch with master merged into it without recorded release cut`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(2)
    exec("git", "merge", "--no-edit", "origin/master")
    commit("fix")

    // The first-parent count still starts from the original cut: pin, merge and fix commits
    assertVersion("1.69.0-rc.3")
    assertThat(warnings).satisfiesExactly(
      { assertThat(it).startsWith("No release cut is recorded") },
      {
        assertThat(it)
          .startsWith("release/v1.69.x looks corrupted, master was merged into it")
          .contains(gitOutput("rev-parse", "origin/master"), gitOutput("rev-parse", "HEAD~3"))
      },
    )
  }

  @Test
  fun `should increment patch after line tag on release branch`() {
    initReleaseBranchWithLineTag()
    commit("backport")

    assertVersion("1.69.1-rc.1", releaseCut = "0123456789abcdef0123456789abcdef01234567")
    // The release cut is only read before the line tag
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should increment patch on line tag checked out by a GitLab release branch pipeline`() {
    initReleaseBranchWithLineTag()
    exec("git", "switch", "--detach", "v1.69.0")

    assertVersion("1.69.1-rc.0", branch = "release/v1.69.x", env = mapOf("GITLAB_CI" to "true"))
  }

  @Test
  fun `should use exact version on line tag in GitLab tag pipeline`() {
    initReleaseBranchWithLineTag()
    exec("git", "switch", "--detach", "v1.69.0")

    // The plugin keeps the release branch name when CI_COMMIT_BRANCH is unset
    assertVersion(
      "1.69.0",
      branch = "release/v1.69.x",
      env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to "v1.69.0"),
    )
  }

  @Test
  fun `should use exact version on release branch commit in GitLab tag pipeline without CI_COMMIT_BRANCH`() {
    initReleaseBranchWithLineTag()
    commit("backport")
    exec("git", "tag", "v1.69.1", "-m", "")
    exec("git", "switch", "--detach", "v1.69.1")

    // GitLab tag pipelines leave CI_COMMIT_BRANCH unset, so the plugin keeps the detached HEAD
    assertVersion("1.69.1", branch = "HEAD", env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to "v1.69.1"))
  }

  @Test
  fun `should use CI tag among two version tags on the same commit`() {
    initReleaseBranchWithLineTag()
    exec("git", "tag", "v1.69.1", "-m", "")
    exec("git", "switch", "--detach", "v1.69.0")

    for (tag in listOf("v1.69.0", "v1.69.1")) {
      assertVersion(tag.removePrefix("v"), branch = "HEAD", env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to tag))
    }
  }

  @Test
  fun `should use CI tag over prerelease tag on the same commit`() {
    initReleaseBranchWithLineTag()
    exec("git", "tag", "v1.69.0-RC1", "v1.69.0", "-m", "")
    exec("git", "switch", "--detach", "v1.69.0")

    assertVersion(
      "1.69.0-ddprof",
      branch = "HEAD",
      env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to "v1.69.0"),
      qualifier = "ddprof",
    )
  }

  @Test
  fun `should ignore CI tag not pointing at HEAD`() {
    initReleaseBranchWithLineTag()
    commit("backport")

    assertVersion("1.69.1-rc.1", env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to "v1.69.0"))
  }

  @Test
  fun `should ignore prerelease tag on release branch before line tag`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "tag", "v1.69.0-RC1", "-m", "")
    commit("fix")

    assertVersion("1.69.0-rc.2", releaseCut = cut)
    assertThat(warnings).isEmpty()
  }

  @Test
  fun `should ignore prerelease tag as last tag on master`() {
    initMasterWithOrigin()
    exec("git", "tag", "v1.69.0-RC1", "-m", "")
    commit("master-after-rc")

    assertVersion("1.69.0-SNAPSHOT")
  }

  @Test
  fun `should warn and fall back to master merge base when recorded release cut is not a full commit SHA`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")

    for (releaseCut in listOf("HEAD", "release/v1.69.x", gitOutput("rev-parse", "--short", "HEAD~1"))) {
      warnings.clear()
      assertVersion("1.69.0-rc.1", releaseCut = releaseCut)
      assertThat(warnings).singleElement().asString()
        .startsWith("The recorded release cut $releaseCut (tracerVersion.releaseCut) must be a full commit SHA")
    }
  }

  @Test
  fun `should count from merge base on release branch without any tag`() {
    initRepo()
    exec("git", "branch", "-m", "master")
    cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1")
  }

  @Test
  fun `should not fail on release branch without any tag nor master`() {
    initRepo()
    cutReleaseBranch()
    commit("pin-system-tests")

    // No cut to count from: rc.0, with warnings
    assertVersion("1.69.0-rc.0")
    assertThat(warnings).hasSize(2)
  }

  @Test
  fun `should ignore older line tag on release branch`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "tag", "v1.68.1", "-m", "")
    commit("fix")

    assertVersion("1.69.0-rc.2", releaseCut = cut)
  }

  @Test
  fun `should not take commit hash for a tag with empty tag prefix before line tag`() {
    initRepo()
    exec("git", "branch", "-m", "master")
    exec("git", "tag", "1.68.0", "-m", "")
    commit("master-commit")
    val cut = cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1", releaseCut = cut, tagPrefix = "")

    exec("git", "tag", "1.69.0", "-m", "")
    commit("backport")

    assertVersion("1.69.1-rc.1", releaseCut = cut, tagPrefix = "")
  }

  @Test
  fun `should keep last tag version line on unparsable release branch`() {
    initMasterWithOrigin()
    exec("git", "switch", "-c", "release/v1.69.x-hotfix")
    commit("pin-system-tests")

    assertVersion("1.68.1-rc.2", nextDevelopment = "1.70.0")
  }

  @Test
  fun `should mark qualifier and dirtiness on release branch before line tag`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    writeFile("pin-system-tests.txt", "An uncommitted modification", append = true)

    assertVersion("1.69.0-ddprof-rc.1-DIRTY", detectDirty = true, qualifier = "ddprof", releaseCut = cut)
  }

  @Test
  fun `should use higher next development version on master`() {
    initMasterWithOrigin()
    commit("master-after-cut")

    assertVersion("1.70.0-SNAPSHOT", nextDevelopment = "1.70.0")
  }

  @Test
  fun `should use higher next development version on feature branch`() {
    initMasterWithOrigin()
    exec("git", "switch", "-c", "mo/feature")
    commit("feature")

    assertVersion("1.70.0-SNAPSHOT", nextDevelopment = "1.70.0")
  }

  @Test
  fun `should increment minor of last tag on master with stale next development version`() {
    initMasterWithOrigin()
    exec("git", "tag", "v1.69.0", "-m", "")
    commit("master-after-tag")

    assertVersion("1.70.0-SNAPSHOT", nextDevelopment = "1.69.0")
  }

  @Test
  fun `should increment minor of last tag on master without next development version`() {
    initMasterWithOrigin()
    commit("another-master-commit")

    assertVersion("1.69.0-SNAPSHOT")
  }

  @Test
  fun `should ignore release branches of origin on master`() {
    initMasterWithOrigin()
    // Neither fetched nor looked up: the version never depends on remote refs
    exec("git", "push", "origin", "HEAD:refs/heads/release/v1.69.x")
    exec("git", "remote", "set-url", "origin", File(originDir, "missing").absolutePath)
    commit("master-after-cut")

    assertVersion("1.69.0-SNAPSHOT")
  }

  @Test
  fun `should use exact version on master tag with next development version`() {
    initMasterRepo()
    exec("git", "switch", "--detach", "v1.68.0")

    assertVersion("1.68.0", branch = "master", nextDevelopment = "1.70.0")
  }

  @Test
  fun `should mark qualifier and dirtiness on master with next development version`() {
    initMasterWithOrigin()
    commit("master-after-cut")
    writeFile("master-after-cut.txt", "An uncommitted modification", append = true)

    assertVersion("1.70.0-ddprof-SNAPSHOT-DIRTY", detectDirty = true, qualifier = "ddprof", nextDevelopment = "1.70.0")
  }

  @Test
  fun `should use next development version on shallow clone without tags`(@TempDir cloneDir: File) {
    initMasterWithOrigin()
    commit("master-after-cut")
    exec("git", "push", "origin", "master")
    exec(cloneDir, "git", "clone", "--depth", "1", "file://${originDir.absolutePath}", ".")

    assertVersion("1.70.0-SNAPSHOT", branch = "master", nextDevelopment = "1.70.0", repoDir = cloneDir)
    assertVersion("1.70.0-ddprof-SNAPSHOT", branch = "master", qualifier = "ddprof", nextDevelopment = "1.70.0", repoDir = cloneDir)
    assertVersion("0.1.0-SNAPSHOT", branch = "master", repoDir = cloneDir)
  }

  @Test
  fun `should mark dirtiness with next development version on master without tags`() {
    initRepo()
    exec("git", "branch", "-m", "master")
    writeFile("README.md", "An uncommitted modification", append = true)

    assertVersion("1.70.0-SNAPSHOT-DIRTY", detectDirty = true, nextDevelopment = "1.70.0")
    assertVersion("0.1.0-SNAPSHOT", detectDirty = true)
  }

  /** Initializes a repository on main with a first commit. */
  private fun initRepo() {
    writeFile("README.md", "test repository")
    initGitRepo()
  }

  /** Initializes a repository on master with a `v1.68.0` tag followed by a commit. */
  private fun initMasterRepo() {
    initRepo()
    exec("git", "branch", "-m", "master")
    exec("git", "tag", "v1.68.0", "-m", "")
    commit("master-commit")
  }

  /** Same as [initMasterRepo], with master pushed to a local bare `origin` repository. */
  private fun initMasterWithOrigin() {
    initMasterRepo()
    exec(originDir, "git", "init", "--bare")
    exec("git", "remote", "add", "origin", originDir.absolutePath)
    exec("git", "push", "origin", "master")
    exec("git", "fetch", "origin")
  }

  /** Cuts `release/v1.69.x` from master, adds a commit, and tags it `v1.69.0`. */
  private fun initReleaseBranchWithLineTag() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "tag", "v1.69.0", "-m", "")
    // Master moves on without the release tag
    exec("git", "switch", "master")
    commit("master-after-cut")
    exec("git", "push", "origin", "master")
    exec("git", "switch", "release/v1.69.x")
  }

  /** Cuts `release/v1.69.x` from HEAD and returns the cut commit SHA. */
  private fun cutReleaseBranch(): String {
    exec("git", "switch", "-c", "release/v1.69.x")
    return gitOutput("rev-parse", "HEAD")
  }

  /** Adds commits to origin master after the release branch cut, then switches back. */
  private fun advanceOriginMaster(commits: Int) {
    exec("git", "switch", "master")
    repeat(commits) { commit("master-after-cut-$it") }
    exec("git", "push", "origin", "master")
    exec("git", "fetch", "origin")
    exec("git", "switch", "release/v1.69.x")
  }

  private fun commit(name: String) {
    writeFile("$name.txt", name)
    commitAll(name)
  }

  private fun gitOutput(vararg args: String): String = ProcessBuilder("git", *args)
    .directory(projectDir)
    .start()
    .let { process -> process.inputStream.bufferedReader().readText().trim().also { process.waitFor() } }

  private fun currentBranch(): String = gitOutput("rev-parse", "--abbrev-ref", "HEAD")

  /**
   * Computes the version of the [projectDir] repository like the tracer version plugin does.
   *
   * @param branch the branch the plugin resolves, defaults to the checked out branch
   * @param env the GitLab variables deciding whether the checked out tag is the release version
   * @param releaseCut the `tracerVersion.releaseCut` property value
   * @param nextDevelopment the `tracerVersion.nextDevelopment` property value
   * @param repoDir the repository, defaults to [projectDir]
   */
  private fun assertVersion(
    expectedVersion: String,
    branch: String = currentBranch(),
    env: Map<String, String> = emptyMap(),
    detectDirty: Boolean = false,
    qualifier: String? = null,
    releaseCut: String? = null,
    nextDevelopment: String? = null,
    tagPrefix: String = "v",
    repoDir: File = projectDir,
  ) {
    // A project outside the repository, so its files never make the repository dirty
    val project = ProjectBuilder.builder().withProjectDir(gradleProjectDir).build()
    val extension = project.objects.newInstance(TracerVersionExtension::class.java).apply {
      this.detectDirty.set(detectDirty)
      versionQualifier.set(qualifier)
      tagVersionPrefix.set(tagPrefix)
    }
    val isReleaseTag = { tag: String -> "GITLAB_CI" !in env || tag == env["CI_COMMIT_TAG"] }

    // Like the plugin, which passes CI_COMMIT_TAG
    val version = BranchFirstVersioning(project.providers, repoDir) { warnings += it }
      .version(branch, extension, isReleaseTag, releaseCut, nextDevelopment, env["CI_COMMIT_TAG"])

    assertThat(version).isEqualTo(expectedVersion)
  }
}
