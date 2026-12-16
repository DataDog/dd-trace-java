package datadog.trace.civisibility.git;

import static datadog.trace.civisibility.TestUtils.readResource;
import static datadog.trace.civisibility.TestUtils.resourcePath;
import static datadog.trace.civisibility.git.tree.GitTestRepository.GIT_COMMAND_TIMEOUT_MILLIS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.communication.util.IOUtils;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityGitConfig;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.GitInfo;
import datadog.trace.civisibility.git.tree.ShellGitClient;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitClientGitInfoBuilderTest {

  private static final String GIT_FOLDER = ".git";

  @TempDir Path tempDir;

  @Test
  void testGitClientInfoBuilder() throws URISyntaxException, IOException {
    // given
    givenGitRepo();

    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);
    Config config = mock(Config.class);
    CiVisibilityGitConfig ciVisibilityGit = mock(CiVisibilityGitConfig.class);
    when(ciVisibilityGit.remoteName()).thenReturn("origin");
    when(ciVisibilityGit.commandTimeoutMillis()).thenReturn(GIT_COMMAND_TIMEOUT_MILLIS);
    when(config.getCiVisibilityGitConfig()).thenReturn(ciVisibilityGit);

    ShellGitClient.Factory gitClientFactory = new ShellGitClient.Factory(config, metricCollector);
    GitClientGitInfoBuilder infoBuilder = new GitClientGitInfoBuilder(config, gitClientFactory);

    // when
    GitInfo gitInfo = infoBuilder.build(tempDir.toAbsolutePath().toString());

    // then
    CommitInfo commit = gitInfo.getCommit();
    assertEquals("git@github.com:DataDog/dd-trace-dotnet.git", gitInfo.getRepositoryURL());
    assertEquals("master", gitInfo.getBranch());
    assertNull(gitInfo.getTag());
    assertEquals("5b6f3a6dab5972d73a56dff737bd08d995255c08", commit.getSha());
    assertEquals("Tony Redondo", commit.getAuthor().getName());
    assertEquals("tony.redondo@datadoghq.com", commit.getAuthor().getEmail());
    assertEquals("2021-02-26T19:32:13+01:00", commit.getAuthor().getIso8601Date());
    assertEquals("GitHub", commit.getCommitter().getName());
    assertEquals("noreply@github.com", commit.getCommitter().getEmail());
    assertEquals("2021-02-26T19:32:13+01:00", commit.getCommitter().getIso8601Date());
    assertEquals(readResource("ci/git/with_pack_commit_message.txt"), commit.getFullMessage());
  }

  private void givenGitRepo() throws URISyntaxException, IOException {
    givenGitRepo("ci/git/with_pack/git");
  }

  private void givenGitRepo(String resourceName) throws URISyntaxException, IOException {
    Path gitFolder = resourcePath(resourceName);
    Path tempGitFolder = tempDir.resolve(GIT_FOLDER);
    IOUtils.copyFolder(gitFolder, tempGitFolder);
  }
}
