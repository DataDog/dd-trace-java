package datadog.trace.api.civisibility;

import static datadog.trace.api.civisibility.CiVisibilityGitConfig.CI_VISIBILITY_GIT_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.RecordingConfigReporter;
import datadog.config.test.TestConfigs;
import org.junit.jupiter.api.Test;

class CiVisibilityGitConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    CiVisibilityGitConfig config = TestConfigs.create(CI_VISIBILITY_GIT_CONFIG_DESC);

    assertTrue(config.clientEnabled());
    assertTrue(config.uploadEnabled());
    assertTrue(config.unshallowEnabled());
    assertTrue(config.unshallowDefer());
    assertEquals(60_000L, config.uploadTimeoutMillis());
    assertEquals(30_000L, config.commandTimeoutMillis());
    assertEquals("origin", config.remoteName());
    assertNull(config.pullRequestBaseBranch());
    assertNull(config.pullRequestBaseBranchSha());
    assertNull(config.commitHeadSha());
  }

  @Test
  void reportsTheDeclaredDefaults() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();

    TestConfigs.builder().reporter(reporter).build().load(CI_VISIBILITY_GIT_CONFIG_DESC);

    assertEquals(
        asList(
            "DD_CIVISIBILITY_GIT_CLIENT_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_GIT_UPLOAD_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_GIT_UNSHALLOW_ENABLED 1 DEFAULT true",
            "DD_CIVISIBILITY_GIT_UNSHALLOW_DEFER 1 DEFAULT true",
            "DD_CIVISIBILITY_GIT_UPLOAD_TIMEOUT_MILLIS 1 DEFAULT 60000",
            "DD_CIVISIBILITY_GIT_COMMAND_TIMEOUT_MILLIS 1 DEFAULT 30000",
            "DD_CIVISIBILITY_GIT_REMOTE_NAME 1 DEFAULT origin",
            "DD_GIT_PULL_REQUEST_BASE_BRANCH 1 DEFAULT null",
            "DD_GIT_PULL_REQUEST_BASE_BRANCH_SHA 1 DEFAULT null",
            "DD_GIT_COMMIT_HEAD_SHA 1 DEFAULT null"),
        reporter.reports());
  }

  @Test
  void readsConfiguredValues() {
    CiVisibilityGitConfig config =
        TestConfigs.builder()
            .set("DD_CIVISIBILITY_GIT_CLIENT_ENABLED", "false")
            .set("DD_CIVISIBILITY_GIT_UPLOAD_ENABLED", "false")
            .set("DD_CIVISIBILITY_GIT_UNSHALLOW_ENABLED", "false")
            .set("DD_CIVISIBILITY_GIT_UNSHALLOW_DEFER", "false")
            .set("DD_CIVISIBILITY_GIT_UPLOAD_TIMEOUT_MILLIS", "1000")
            .set("DD_CIVISIBILITY_GIT_COMMAND_TIMEOUT_MILLIS", "2000")
            .set("DD_CIVISIBILITY_GIT_REMOTE_NAME", "upstream")
            .set("DD_GIT_PULL_REQUEST_BASE_BRANCH", "main")
            .set("DD_GIT_PULL_REQUEST_BASE_BRANCH_SHA", "abc")
            .set("DD_GIT_COMMIT_HEAD_SHA", "def")
            .build()
            .load(CI_VISIBILITY_GIT_CONFIG_DESC);

    assertFalse(config.clientEnabled());
    assertFalse(config.uploadEnabled());
    assertFalse(config.unshallowEnabled());
    assertFalse(config.unshallowDefer());
    assertEquals(1000L, config.uploadTimeoutMillis());
    assertEquals(2000L, config.commandTimeoutMillis());
    assertEquals("upstream", config.remoteName());
    assertEquals("main", config.pullRequestBaseBranch());
    assertEquals("abc", config.pullRequestBaseBranchSha());
    assertEquals("def", config.commitHeadSha());
  }
}
