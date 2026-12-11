package datadog.gradle.plugin.version

import com.github.zafarkhaja.semver.Version
import datadog.gradle.plugin.version.branchfirst.BranchFirstVersioning
import datadog.gradle.plugin.version.branchfirst.ReleaseLine
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gradle.api.GradleException
import org.junit.jupiter.api.Test
import org.tabletest.junit.TableTest

class BranchFirstVersioningTest {
  // A blank expectedLine means the branch name is not a release line (fromBranch returns null).
  @TableTest(
    """
    scenario                   | branch              | expectedLine
    release line               | release/v1.69.x     | 1.69
    major release line         | release/v2.0.x      | 2.0
    multi-digit line           | release/v10.123.x   | 10.123
    patch branch name          | release/v1.69.1     |
    missing patch placeholder  | release/v1.69       |
    other release-like branch  | release/v1.69.x-ff  |
    nested release-like branch | release/v1.69.x/fix |
    master                     | master              |
    feature branch             | mo/release/v1.69.x  |
    """
  )
  fun parsesReleaseLineFromBranchName(branch: String, expectedLine: String?) {
    assertThat(ReleaseLine.fromBranch(branch)?.toString()).isEqualTo(expectedLine)
  }

  // A blank nextDevelopment means the property is absent.
  @TableTest(
    """
    scenario                  | lastTag | nextDevelopment | expectedVersion
    absent                    | 1.68.0  |                 | 1.69.0
    blank                     | 1.68.0  | ' '             | 1.69.0
    stale equal to next minor | 1.68.0  | 1.69.0          | 1.69.0
    stale below next minor    | 1.69.0  | 1.69.0          | 1.70.0
    release branch cut        | 1.68.0  | 1.70.0          | 1.70.0
    new major                 | 1.99.0  | 2.0.0           | 2.0.0
    numeric not lexical order | 1.9.0   | 1.10.0          | 1.10.0
    """
  )
  fun computesNextDevelopmentVersion(lastTag: String, nextDevelopment: String?, expectedVersion: String) {
    assertThat(BranchFirstVersioning.nextDevelopmentVersion(Version.parse(lastTag), nextDevelopment).toString())
      .isEqualTo(expectedVersion)
  }

  @Test
  fun rejectsInvalidNextDevelopmentVersion() {
    assertThatThrownBy { BranchFirstVersioning.nextDevelopmentVersion(Version.parse("1.68.0"), "1.70") }
      .isInstanceOf(GradleException::class.java)
      .hasMessageContaining("tracerVersion.nextDevelopment")
  }

  @TableTest(
    """
    scenario               | commitsSinceCut | qualifier | dirty | useSnapshot | expectedVersion
    at branch cut          | 0               |           | false | true        | 1.69.0-rc.0
    after pin commit       | 1               |           | false | true        | 1.69.0-rc.1
    with qualifier         | 2               | ddprof    | false | true        | 1.69.0-ddprof-rc.2
    blank qualifier        | 2               | ' '       | false | true        | 1.69.0-rc.2
    dirty with snapshot    | 1               |           | true  | true        | 1.69.0-rc.1-DIRTY
    dirty without snapshot | 1               |           | true  | false       | 1.69.0-rc.1-dirty
    qualifier and dirty    | 3               | ddprof    | true  | true        | 1.69.0-ddprof-rc.3-DIRTY
    """
  )
  fun buildsFirstReleaseCandidateVersion(
    commitsSinceCut: Int,
    qualifier: String?,
    dirty: Boolean,
    useSnapshot: Boolean,
    expectedVersion: String,
  ) {
    val version = BranchFirstVersioning.firstReleaseCandidateVersion(
      ReleaseLine(1, 69),
      commitsSinceCut,
      qualifier,
      dirty,
      useSnapshot,
    )
    assertThat(version).isEqualTo(expectedVersion)
  }
}
