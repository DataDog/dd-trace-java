package datadog.gradle.plugin.version.branchfirst

import datadog.gradle.plugin.version.RELEASE_BRANCH_PREFIX

internal data class ReleaseLine(val major: Int, val minor: Int) {
  override fun toString(): String = "$major.$minor"

  companion object {
    private val BRANCH_REGEX = Regex("$RELEASE_BRANCH_PREFIX(\\d+)\\.(\\d+)\\.x")

    fun fromBranch(branch: String): ReleaseLine? {
      val (major, minor) = BRANCH_REGEX.matchEntire(branch)?.destructured ?: return null
      return ReleaseLine(major.toIntOrNull() ?: return null, minor.toIntOrNull() ?: return null)
    }
  }
}
