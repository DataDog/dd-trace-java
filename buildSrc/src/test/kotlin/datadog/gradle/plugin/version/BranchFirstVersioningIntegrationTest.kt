package datadog.gradle.plugin.version

import datadog.gradle.plugin.version.TracerVersionPlugin.TracerVersionExtension
import datadog.gradle.plugin.version.branchfirst.BranchFirstVersioning
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gradle.api.GradleException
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

  @Test
  fun `should build first release candidate at recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()

    assertVersion("1.69.0-rc.0", releaseCut = cut)
  }

  @Test
  fun `should count release branch commits since recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")

    assertVersion("1.69.0-rc.1", releaseCut = cut)
  }

  @Test
  fun `should not count master commits after recorded release cut`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(3)

    assertVersion("1.69.0-rc.1", releaseCut = cut)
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
  }

  @Test
  fun `should ignore stale local master with recorded release cut`() {
    initMasterRepo()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    // The local master branch was not updated before the release branch was cut
    exec("git", "branch", "-f", "master", "v1.68.0")

    assertVersion("1.69.0-rc.1", releaseCut = cut)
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
  fun `should count first-parent commits on a release branch with a merged fix`() {
    initMasterWithOrigin()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "switch", "-c", "fix")
    commit("fix")
    exec("git", "switch", "release/v1.69.x")
    exec("git", "merge", "--no-ff", "--no-edit", "fix")

    // The pin and merge commits
    assertVersion("1.69.0-rc.2", releaseCut = cut)
  }

  @Test
  fun `should require the recorded cut before the final tag`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")

    assertThatThrownBy { computeVersion() }
      .isInstanceOf(GradleException::class.java)
      .hasMessageContaining("Set tracerVersion.releaseCut to the full commit SHA")
    assertThatThrownBy { computeVersion(releaseCut = "HEAD") }
      .isInstanceOf(GradleException::class.java)
      .hasMessageContaining("Set tracerVersion.releaseCut to the full commit SHA")
  }

  @Test
  fun `should reject a cut only reachable through a merge`() {
    initMasterWithOrigin()
    cutReleaseBranch()
    commit("pin-system-tests")
    advanceOriginMaster(1)
    exec("git", "merge", "--no-edit", "origin/master")

    val mergedCommit = gitOutput("rev-parse", "origin/master")
    assertThatThrownBy { computeVersion(releaseCut = mergedCommit) }
      .isInstanceOf(GradleException::class.java)
      .hasMessageContaining("is not on the first-parent history of release/v1.69.x")
  }

  @Test
  fun `should increment patch after line tag in a single-branch checkout`() {
    initReleaseBranchWithLineTag()
    commit("backport")

    val source = projectDir.toPath().toUri().toString()
    val checkout = File(gradleProjectDir, "release-checkout")
    exec("git", "clone", "--single-branch", "--branch", "release/v1.69.x", source, checkout.path)
    assertThat(computeVersion(checkout = checkout)).isEqualTo("1.69.1-rc.1")

    val shallowCheckout = File(gradleProjectDir, "shallow-checkout")
    exec("git", "clone", "--depth=1", "--branch", "release/v1.69.x", source, shallowCheckout.path)
    assertThatThrownBy { computeVersion(checkout = shallowCheckout, releaseCut = gitOutput("rev-parse", "HEAD~2")) }
      .isInstanceOf(GradleException::class.java)
      .hasMessageContaining("fetch the release branch history and tags")
  }

  @Test
  fun `should ignore prerelease tags before and after the first final tag`() {
    initMasterRepo()
    val cut = cutReleaseBranch()
    commit("pin-system-tests")
    exec("git", "tag", "v1.69.0-RC1", "-m", "")

    assertVersion("1.69.0-rc.1", releaseCut = cut)

    exec("git", "tag", "v1.69.0", "-m", "")
    commit("backport")
    exec("git", "tag", "v1.69.1-RC1", "-m", "")

    assertVersion("1.69.1-rc.1")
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

    // GitLab omits CI_COMMIT_BRANCH in tag pipelines, leaving the branch as HEAD.
    assertVersion(
      "1.69.0",
      env = mapOf("GITLAB_CI" to "true", "CI_COMMIT_TAG" to "v1.69.0"),
    )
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
    exec("git", "push", "origin", "master", "refs/tags/v1.68.0")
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
  ) {
    assertThat(computeVersion(branch, env, detectDirty, qualifier, releaseCut, nextDevelopment, tagPrefix))
      .isEqualTo(expectedVersion)
  }

  private fun computeVersion(
    branch: String = currentBranch(),
    env: Map<String, String> = emptyMap(),
    detectDirty: Boolean = false,
    qualifier: String? = null,
    releaseCut: String? = null,
    nextDevelopment: String? = null,
    tagPrefix: String = "v",
    checkout: File = projectDir,
  ): String {
    // A project outside the repository, so its files never make the repository dirty
    val project = ProjectBuilder.builder().withProjectDir(gradleProjectDir).build()
    val extension = project.objects.newInstance(TracerVersionExtension::class.java).apply {
      this.detectDirty.set(detectDirty)
      versionQualifier.set(qualifier)
      tagVersionPrefix.set(tagPrefix)
    }
    val isReleaseTag = { tag: String -> "GITLAB_CI" !in env || tag == env["CI_COMMIT_TAG"] }

    return BranchFirstVersioning(GitVersion(project.providers, checkout))
      .version(branch, extension, isReleaseTag, releaseCut, nextDevelopment)
  }
}
