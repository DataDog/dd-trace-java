package datadog.trace.api;

import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_CODE_COVERAGE_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_CODE_COVERAGE_INCLUDES;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_GIT_REMOTE_NAME;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_GIT_UPLOAD_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.GIT_PULL_REQUEST_BASE_BRANCH;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Tests that {@link Config} reads the CI Visibility git and code coverage groups. */
@ExtendWith(WithConfigExtension.class)
class ConfigCiVisibilityGitCoverageTest {
  @Test
  @SuppressWarnings("deprecation")
  @WithConfig(key = CIVISIBILITY_GIT_UPLOAD_ENABLED, value = "false")
  @WithConfig(key = CIVISIBILITY_GIT_REMOTE_NAME, value = "upstream")
  @WithConfig(key = GIT_PULL_REQUEST_BASE_BRANCH, value = "main")
  @WithConfig(key = CIVISIBILITY_CODE_COVERAGE_ENABLED, value = "false")
  @WithConfig(key = CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED, value = "false")
  @WithConfig(key = CIVISIBILITY_CODE_COVERAGE_INCLUDES, value = "com.example.*")
  void readsSettingsFromTheGroups() {
    Config config = Config.get();

    assertFalse(config.isCiVisibilityGitUploadEnabled());
    assertEquals("upstream", config.getCiVisibilityGitRemoteName());
    assertEquals("main", config.getGitPullRequestBaseBranch());
    assertFalse(config.isCiVisibilityCodeCoverageEnabled());
    assertFalse(config.isCiVisibilityCoverageLinesEnabled());
    assertTrue(config.isCiVisibilityCoverageLinesDisabled());
    assertEquals(asList("com.example.*"), config.getCiVisibilityCodeCoverageIncludes());
    assertArrayEquals(
        new String[] {"com/example/"}, config.getCiVisibilityCodeCoverageIncludedPackages());
  }

  @Test
  void readsTheDefaults() {
    Config config = Config.get();

    assertTrue(config.getCiVisibilityGitConfig().uploadEnabled());
    assertEquals("origin", config.getCiVisibilityGitConfig().remoteName());
    assertTrue(config.getCiVisibilityCoverageConfig().enabled());
    assertFalse(config.getCiVisibilityCoverageConfig().linesEnabled());
  }

  @Test
  void readsTheGroupsFromOverrideProperties() {
    Properties properties = new Properties();
    properties.setProperty(CIVISIBILITY_GIT_REMOTE_NAME, "upstream");
    properties.setProperty(CIVISIBILITY_CODE_COVERAGE_ENABLED, "false");

    Config config = Config.get(properties);

    assertEquals("upstream", config.getCiVisibilityGitConfig().remoteName());
    assertFalse(config.getCiVisibilityCoverageConfig().enabled());
    assertEquals("origin", Config.get().getCiVisibilityGitConfig().remoteName());
  }
}
