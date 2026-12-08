package datadog.trace.civisibility.git;

import static datadog.trace.civisibility.TestUtils.readResource;
import static datadog.trace.civisibility.TestUtils.resourcePath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.communication.util.IOUtils;
import datadog.trace.api.Config;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.GitInfo;
import datadog.trace.civisibility.git.tree.ShellGitClient;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitClientGitInfoBuilderTest {

  private static final long GIT_COMMAND_TIMEOUT_MILLIS = 10_000;

  private static final String GIT_FOLDER = ".git";

  @TempDir Path tempDir;

  @Test
  void testGitClientInfoBuilder() throws URISyntaxException, IOException {
    // given
    givenGitRepo();

    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);
    Config config = mock(Config.class);
    when(config.getCiVisibilityGitRemoteName()).thenReturn("origin");
    when(config.getCiVisibilityGitCommandTimeoutMillis()).thenReturn(GIT_COMMAND_TIMEOUT_MILLIS);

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
    Files.createDirectories(tempGitFolder);
    IOUtils.copyFolder(gitFolder, tempGitFolder);
  }
}
