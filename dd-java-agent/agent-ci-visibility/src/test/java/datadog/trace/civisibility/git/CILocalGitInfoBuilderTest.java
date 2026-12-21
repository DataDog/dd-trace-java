package datadog.trace.civisibility.git;

import static datadog.trace.civisibility.TestUtils.resourcePath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.GitInfo;
import datadog.trace.civisibility.git.tree.GitClient;
import java.net.URISyntaxException;
import org.junit.jupiter.api.Test;

class CILocalGitInfoBuilderTest {

  @Test
  void returnsEmptyGitInfoWhenRepositoryPathIsNotSpecified() {
    // setup
    GitClient.Factory gitClientFactory = givenGitClientFactory();

    CILocalGitInfoBuilder builder = new CILocalGitInfoBuilder(gitClientFactory, ".git");

    // when
    GitInfo gitInfo = builder.build(null);

    // then
    assertNotNull(gitInfo);
    assertTrue(gitInfo.isEmpty());
  }

  @Test
  void parsesGitInfo() throws URISyntaxException {
    // setup
    GitClient.Factory gitClientFactory = givenGitClientFactory();

    CILocalGitInfoBuilder builder =
        new CILocalGitInfoBuilder(gitClientFactory, "git_folder_for_tests");
    String workspace = resourcePath("ci/ci_workspace_for_tests").toString();

    // when
    GitInfo gitInfo = builder.build(workspace);

    // then
    assertNotNull(gitInfo);
    assertFalse(gitInfo.isEmpty());
    CommitInfo commit = gitInfo.getCommit();
    assertEquals("https://some-host/some-user/some-repo.git", gitInfo.getRepositoryURL());
    assertEquals("master", gitInfo.getBranch());
    assertEquals("0797c248e019314fc1d91a483e859b32f4509953", commit.getSha());
    assertEquals("This is a commit message\n", commit.getFullMessage());
    assertEquals("John Doe", commit.getAuthor().getName());
    assertEquals("john@doe.com", commit.getAuthor().getEmail());
    assertEquals("2021-02-12T13:47:48.000Z", commit.getAuthor().getIso8601Date());
    assertEquals("Jane Doe", commit.getCommitter().getName());
    assertEquals("jane@doe.com", commit.getCommitter().getEmail());
    assertEquals("2021-02-12T13:48:44.000Z", commit.getCommitter().getIso8601Date());
  }

  private static GitClient.Factory givenGitClientFactory() {
    GitClient.Factory gitClientFactory = mock(GitClient.Factory.class);
    when(gitClientFactory.create(any())).thenReturn(mock(GitClient.class));
    return gitClientFactory;
  }
}
