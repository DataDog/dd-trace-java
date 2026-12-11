package datadog.trace.civisibility.git;

import static datadog.trace.civisibility.TestUtils.resourcePath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.net.URISyntaxException;
import org.tabletest.junit.TableTest;

class GitConfigTest {
  @TableTest({
      "scenario         | workspace               | section             | key | "
      + "expectedValue                        ",
      "null path        |                         |                     |     |          "
      + "                            ",
      "empty path       | ''                      |                     |     |          "
      + "                            ",
      "empty config     | ci/git/empty_config     |                     |     |          "
      + "                            ",
      "initial config   | ci/git/initial_config   | core                |     |          "
      + "                            ",
      "with repo config | ci/git/with_repo_config | 'remote \"origin\"' | url | https:"
      + "//some-host/user/repository.git"
  })
  void testParsingTheGitConfigFile(
      String workspace,
      String section,
      String key,
      String expectedValue
  ) throws URISyntaxException {
    // setup
    String gitConfigPath = workspace == null || workspace.isEmpty()
        ? workspace
        : resourcePath(workspace + "/config").toString();
    GitConfig gitConfig = new GitConfig(gitConfigPath);
    // when
    String value = gitConfig.getString(section, key);
    // then
    assertEquals(expectedValue, value);
  }
}
