package datadog.trace.civisibility;

import static datadog.trace.civisibility.Constants.DDCI_PULL_REQUEST_SOURCE_SHA;
import static datadog.trace.civisibility.Constants.DDCI_PULL_REQUEST_TARGET_SHA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityConfig;
import datadog.trace.api.civisibility.CiVisibilityGitConfig;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.PersonInfo;
import datadog.trace.civisibility.ci.CIProviderInfo;
import datadog.trace.civisibility.ci.PullRequestInfo;
import datadog.trace.civisibility.ci.env.CiEnvironment;
import datadog.trace.civisibility.git.tree.GitClient;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CiVisibilityRepoServicesTest {

  @TableTest({
    "scenario                 | parentModuleName | repoSubFolder | serviceName  | moduleName   ",
    "parent module name set   | parent-module    | child-module  | service-name | parent-module",
    "path relative to repo    |                  | child-module  | service-name | child-module ",
    "fallback to service name |                  | ''            | service-name | service-name "
  })
  void testGetParentModuleName(
      String parentModuleName, String repoSubFolder, String serviceName, String moduleName) {
    Config config = mock(Config.class);
    CiVisibilityConfig ciVisibility = mock(CiVisibilityConfig.class);
    when(ciVisibility.moduleName()).thenReturn(parentModuleName);
    when(config.getCiVisibilityConfig()).thenReturn(ciVisibility);
    when(config.getServiceName()).thenReturn(serviceName);

    String repoRoot = "/path/to/repo/root/";
    Path path = Paths.get(repoRoot + repoSubFolder);

    assertEquals(moduleName, CiVisibilityRepoServices.getModuleName(config, repoRoot, path));
  }

  @Test
  void testBuildPrInfo() throws IOException, TimeoutException, InterruptedException {
    PullRequestInfo expectedInfo =
        new PullRequestInfo(
            "master",
            "baseSha",
            null,
            new CommitInfo(
                "sourceSha",
                new PersonInfo("john", "john@doe.com", "never"),
                PersonInfo.NOOP,
                "hello world!"),
            "42");

    Config config = mock(Config.class);
    CiVisibilityGitConfig ciVisibilityGit = mock(CiVisibilityGitConfig.class);
    when(ciVisibilityGit.pullRequestBaseBranch()).thenReturn(expectedInfo.getBaseBranch());
    when(config.getCiVisibilityGitConfig()).thenReturn(ciVisibilityGit);

    CiEnvironment environment = mock(CiEnvironment.class);
    when(environment.get(DDCI_PULL_REQUEST_TARGET_SHA)).thenReturn("targetSha");
    when(environment.get(DDCI_PULL_REQUEST_SOURCE_SHA))
        .thenReturn(expectedInfo.getHeadCommit().getSha());

    CIProviderInfo ciProviderInfo = mock(CIProviderInfo.class);
    when(ciProviderInfo.buildPullRequestInfo())
        .thenReturn(
            new PullRequestInfo(
                null, null, null, CommitInfo.NOOP, expectedInfo.getPullRequestNumber()));

    GitClient gitClient = mock(GitClient.class);
    when(gitClient.getMergeBase("targetSha", "sourceSha"))
        .thenReturn(expectedInfo.getBaseBranchSha());
    when(gitClient.getCommitInfo("sourceSha", true)).thenReturn(expectedInfo.getHeadCommit());

    assertEquals(
        expectedInfo,
        CiVisibilityRepoServices.buildPullRequestInfo(
            config, environment, ciProviderInfo, gitClient, true));
  }
}
