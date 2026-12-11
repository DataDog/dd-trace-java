package datadog.trace.civisibility.git.tree;

import static datadog.trace.civisibility.TestUtils.resourcePath;
import static datadog.trace.civisibility.git.tree.GitTestRepository.HEAD_SHA;
import static datadog.trace.civisibility.git.tree.GitTestRepository.OLD_COMMIT_SHA;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import datadog.communication.util.IOUtils;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityGitConfig;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.GitInfo;
import datadog.trace.api.git.GitInfoProvider;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitDataUploaderImplTest {

  private static final long TIMEOUT_MILLIS = 15_000;

  @TempDir Path tempDir;

  @Test
  void testGitDataUploading() throws Exception {
    // given
    givenGitRepo();

    String repoRoot = tempDir.toString();
    String repoUrl = "<mockRepositoryUrl>";

    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);

    Config config = mock(Config.class);
    CiVisibilityGitConfig ciVisibilityGit = mock(CiVisibilityGitConfig.class);
    when(ciVisibilityGit.uploadTimeoutMillis()).thenReturn(15_000L);
    when(config.getCiVisibilityGitConfig()).thenReturn(ciVisibilityGit);
    GitDataApi api = mock(GitDataApi.class);
    GitInfoProvider gitInfoProvider = mock(GitInfoProvider.class);
    when(gitInfoProvider.getGitInfo(repoRoot))
        .thenReturn(new GitInfo(repoUrl, null, null, new CommitInfo(HEAD_SHA)));

    List<String> latestCommits =
        asList(HEAD_SHA, OLD_COMMIT_SHA, "31ca182c0474f6265e660498c4fbcf775e23bba0");
    when(api.searchCommits(repoUrl, latestCommits))
        .thenReturn(asList(OLD_COMMIT_SHA, "31ca182c0474f6265e660498c4fbcf775e23bba0"));
    // the pack file is deleted once uploaded, so its contents are captured during the call
    List<byte[]> uploadedPackFiles = new ArrayList<>();
    doAnswer(
            invocation -> {
              Path packFile = invocation.getArgument(2);
              uploadedPackFiles.add(Files.readAllBytes(packFile));
              return null;
            })
        .when(api)
        .uploadPackFile(eq(repoUrl), eq(HEAD_SHA), any(Path.class));

    ShellGitClient gitClient =
        new ShellGitClient(metricCollector, repoRoot, "25 years ago", 3, TIMEOUT_MILLIS);
    GitRepoUnshallow unshallow = new GitRepoUnshallow(config, gitClient);
    GitDataUploaderImpl uploader =
        new GitDataUploaderImpl(
            config,
            metricCollector,
            api,
            gitClient,
            unshallow,
            gitInfoProvider,
            repoRoot,
            "origin");

    // when
    Future<Void> future = uploader.startOrObserveGitDataUpload();
    future.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);

    // then
    verify(api).searchCommits(repoUrl, latestCommits);
    verify(api).uploadPackFile(eq(repoUrl), eq(HEAD_SHA), any(Path.class));
    verifyNoMoreInteractions(api);
    assertEquals(1, uploadedPackFiles.size());
    assertArrayEquals(
        Files.readAllBytes(resourcePath("ci/git/uploadedPackFile.pack")), uploadedPackFiles.get(0));
  }

  private void givenGitRepo() throws URISyntaxException, IOException {
    Path gitFolder = resourcePath("ci/git/with_pack/git");
    Path tempGitFolder = tempDir.resolve(".git");
    IOUtils.copyFolder(gitFolder, tempGitFolder);
  }
}
