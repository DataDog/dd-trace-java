package datadog.trace.civisibility.git.tree;

import static datadog.communication.util.IOUtils.copyFolder;
import static datadog.trace.civisibility.TestUtils.lines;
import static datadog.trace.civisibility.TestUtils.resourcePath;
import static datadog.trace.civisibility.git.tree.GitClient.HEAD;
import static datadog.trace.civisibility.git.tree.GitTestRepository.GIT_COMMAND_TIMEOUT_MILLIS;
import static datadog.trace.civisibility.git.tree.GitTestRepository.HEAD_SHA;
import static datadog.trace.civisibility.git.tree.GitTestRepository.OLD_COMMIT_SHA;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.civisibility.diff.LineDiff;
import datadog.trace.civisibility.git.GitObject;
import datadog.trace.civisibility.git.pack.GitPackObject;
import datadog.trace.civisibility.git.pack.V2PackGitInfoExtractor;
import datadog.trace.civisibility.git.tree.ShellGitClient.BaseBranchMetric;
import datadog.trace.civisibility.telemetry.CiVisibilityMetricCollectorImpl;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

class GitClientTest {
  private static final String GIT_FOLDER = ".git";
  private static final String SHALLOW_ORIGIN = "ci/git/shallow_with_origin/origin";
  private static final String SHALLOW_REPO = "ci/git/shallow_with_origin/repo";
  @TempDir
  Path tempDir;

  @Test
  void testFindGitRepoRootWithGitDirectory() throws Exception {
    // given
    givenGitRepo();
    // when
    String repoRoot = ShellGitClient.findGitRepositoryRoot(tempDir.toFile());
    // then
    assertEquals(tempDir.toAbsolutePath().toString(), repoRoot);
    // when
    Path subDir = tempDir.resolve("subdir");
    Files.createDirectories(subDir);
    repoRoot = ShellGitClient.findGitRepositoryRoot(subDir.toFile());
    // then
    assertEquals(tempDir.toAbsolutePath().toString(), repoRoot);
  }

  @Test
  void testFindGitRepoRootWithGitFileWorktree() throws Exception {
    // given
    givenGitWorktree("ci/git/worktree");
    // when
    String repoRoot = ShellGitClient.findGitRepositoryRoot(tempDir.toFile());
    // then
    assertEquals(tempDir.toAbsolutePath().toString(), repoRoot);
    // when
    Path subDir = tempDir.resolve("subdir");
    Files.createDirectories(subDir);
    repoRoot = ShellGitClient.findGitRepositoryRoot(subDir.toFile());
    // then
    assertEquals(tempDir.toAbsolutePath().toString(), repoRoot);
  }

  @Test
  void testFindGitRepoRootDefaultsToOriginalWhenNoGit() throws IOException {
    // given
    Path dirWithNoGit = tempDir.resolve("no_git_here");
    Files.createDirectories(dirWithNoGit);
    // when
    String repoRoot = ShellGitClient.findGitRepositoryRoot(dirWithNoGit.toFile());
    // then
    assertEquals(dirWithNoGit.toAbsolutePath().toString(), repoRoot);
  }

  @Test
  void testIsNotShallow() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    boolean shallow = gitClient.isShallow();
    // then
    assertFalse(shallow);
  }

  @Test
  void testIsShallow() throws Exception {
    // given
    givenGitRepos(SHALLOW_ORIGIN, SHALLOW_REPO);
    // when
    ShellGitClient gitClient = givenGitClient("repo");
    boolean shallow = gitClient.isShallow();
    // then
    assertTrue(shallow);
  }

  @Test
  void testRepoRoot() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    String repoRoot = gitClient.getRepoRoot();
    // then
    assertEquals(tempDir.toRealPath().toString(), repoRoot);
  }

  @Test
  void testGetUpstreamBranchSha() throws Exception {
    // given
    givenGitRepos(SHALLOW_ORIGIN, SHALLOW_REPO);
    // when
    ShellGitClient gitClient = givenGitClient("repo");
    String upstreamBranch = gitClient.getUpstreamBranchSha();
    // then
    assertEquals("c76ef954d23f8fdb42dcf2fe956d6af5a31fe7bd", upstreamBranch);
  }

  @TableTest({
    "scenario | remoteSha",
    "sha-HEAD | HEAD     ",
    "sha-null |          "
  })
  void testUnshallow(String remoteSha) throws Exception {
    // given
    givenGitRepos(SHALLOW_ORIGIN, SHALLOW_REPO);
    // when
    ShellGitClient gitClient = givenGitClient("repo");
    boolean shallow = gitClient.isShallow();
    List<String> commits = gitClient.getLatestCommits();
    // then
    assertTrue(shallow);
    assertEquals(1, commits.size());
    // when
    gitClient.unshallow(remoteSha);
    shallow = gitClient.isShallow();
    commits = gitClient.getLatestCommits();
    // then
    assertFalse(shallow);
    assertEquals(10, commits.size());
  }

  @Test
  void testGetGitFolder() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    String folder = gitClient.getGitFolder();
    // then
    assertEquals(tempDir.resolve(GIT_FOLDER).toRealPath().toString(), folder);
  }

  @Test
  void testGetRemoteUrl() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    String remoteUrl = gitClient.getRemoteUrl("origin");
    // then
    assertEquals("git@github.com:DataDog/dd-trace-dotnet.git", remoteUrl);
  }

  @Test
  void testGetCurrentBranch() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    String branch = gitClient.getCurrentBranch();
    // then
    assertEquals("master", branch);
  }

  @Test
  void testGetTags() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    List<String> tags = gitClient.getTags(HEAD);
    // then
    assertTrue(tags.isEmpty());
  }

  @Test
  void testGetSha() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    String sha = gitClient.getSha(HEAD);
    // then
    assertEquals(HEAD_SHA, sha);
  }

  @Test
  void testGetCommitInfoWithFetching() throws Exception {
    // given
    givenGitRepos(SHALLOW_ORIGIN, SHALLOW_REPO);
    // when
    String commit = "6e55a15a35ad46f74e4203dd42f7797173a6edcb";
    ShellGitClient gitClient = givenGitClient("repo");
    CommitInfo commitInfo = gitClient.getCommitInfo(commit, false);
    // then
    assertEquals(CommitInfo.NOOP, commitInfo);
    // when
    commitInfo = gitClient.getCommitInfo(commit, true);
    // then
    assertEquals(commit, commitInfo.getSha());
    assertEquals("Test Author", commitInfo.getAuthor().getName());
    assertEquals("test-author@example.com", commitInfo.getAuthor().getEmail());
    assertEquals("2026-03-12T17:02:46+01:00", commitInfo.getAuthor().getIso8601Date());
    assertEquals("Test Author", commitInfo.getCommitter().getName());
    assertEquals("test-author@example.com", commitInfo.getCommitter().getEmail());
    assertEquals("2026-03-12T17:02:46+01:00", commitInfo.getCommitter().getIso8601Date());
    assertEquals("Commit message 0", commitInfo.getFullMessage());
  }

  @Test
  void testGetLatestCommits() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    List<String> commits = gitClient.getLatestCommits();
    // then
    assertEquals(
        asList(
            HEAD_SHA,
            OLD_COMMIT_SHA,
            "31ca182c0474f6265e660498c4fbcf775e23bba0",
            "1bd740dd476c38d4b4d706d3ad7cb59cd0b84f7d",
            "2b788c66fc4b58ce6ca7b94fbaf1b94a3ea3a93e",
            "15d5d8e09cbf369f2fa6929c0b0c74b2b0a22193",
            "6aaa4085c10d16b63a910043e35dbd35d2ef7f1c",
            "10599ae3c17d66d642f9f143b1ff3dd236111e2a",
            "5128e6f336cce5a431df68fa0ec42f8c8d0776b1",
            "0c623e9dab4349960930337c936bf9975456e82f"
        ),
        commits
    );
  }

  @Test
  void testGetObjects() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    List<String> objects =
        gitClient.getObjects(singletonList(OLD_COMMIT_SHA), singletonList(HEAD_SHA));
    // then
    assertEquals(headCommitObjects(), objects);
  }

  @Test
  void testCreatePackFiles() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    Path packFilesDir = gitClient.createPackFiles(headCommitObjects());
    // then
    File indexFile = findFileWithSuffix(packFilesDir, ".idx");
    File packFile = findFileWithSuffix(packFilesDir, ".pack");

    V2PackGitInfoExtractor extractor = new V2PackGitInfoExtractor();
    GitPackObject gitPackObject = extractor.extract(indexFile, packFile, HEAD_SHA);

    assertFalse(gitPackObject.raisedError());
    assertEquals(GitObject.COMMIT_TYPE, gitPackObject.getType());
  }

  @Test
  void testGitDiff() throws Exception {
    // given
    givenGitRepo();
    // when
    ShellGitClient gitClient = givenGitClient();
    LineDiff diff = gitClient.getGitDiff(
        "10599ae3c17d66d642f9f143b1ff3dd236111e2a",
        "6aaa4085c10d16b63a910043e35dbd35d2ef7f1c"
    );
    // then
    assertEquals(
        singletonMap("src/Datadog.Trace/Logging/DatadogLogging.cs", lines(26, 32, 91, 95, 159, 160)),
        diff.getLinesByRelativePath()
    );
  }

  @TableTest({
      "scenario                   | branchName               | remoteName | expected     "
      + "           ",
      "origin prefix              | origin/main              | origin     | main         "
      + "           ",
      "upstream prefix            | upstream/master          | upstream   | master       "
      + "           ",
      "nested branch              | origin/feature/test      | origin     | feature/test "
      + "           ",
      "no prefix                  | main                     | origin     | main         "
      + "           ",
      "other remote prefix        | upstream/main            | origin     | "
      + "upstream/main           ",
      "remote name in branch path | upstream/bad_origin/main | origin     | upstream/bad_"
      + "origin/main",
      "empty branch               | ''                       | origin     | ''           "
      + "           "
  })
  void testRemoveRemotePrefix(String branchName, String remoteName, String expected) {
    ShellGitClient gitClient = givenGitClient();

    assertEquals(expected, gitClient.removeRemotePrefix(branchName, remoteName));
  }

  @TableTest({
    "scenario                | branchA      | branchB     | remoteName | expected",
    "same local branch       | main         | main        | origin     | true    ",
    "remote and local branch | upsteam/main | main        | upsteam    | true    ",
    "same remote branch      | origin/main  | origin/main | origin     | true    ",
    "different branches      | main         | master      | origin     | false   ",
    "different remote branch | upsteam/main | origin/main | origin     | false   "
  })
  void testBranchEquals(String branchA, String branchB, String remoteName, boolean expected) {
    ShellGitClient gitClient = givenGitClient();

    assertEquals(expected, gitClient.branchesEquals(branchA, branchB, remoteName));
  }

  @TableTest({
    "scenario         | branchName          | remoteName | expected",
    "main             | main                | origin     | true    ",
    "master           | master              | origin     | true    ",
    "preprod          | preprod             | origin     | true    ",
    "prod             | prod                | origin     | true    ",
    "dev              | dev                 | origin     | true    ",
    "development      | development         | origin     | true    ",
    "trunk            | trunk               | origin     | true    ",
    "release version  | release/v1.0        | origin     | true    ",
    "release date     | release/2023.1      | origin     | true    ",
    "hotfix name      | hotfix/critical     | origin     | true    ",
    "hotfix issue     | hotfix/bug-123      | origin     | true    ",
    "origin main      | origin/main         | origin     | true    ",
    "origin master    | origin/master       | origin     | true    ",
    "upstream main    | upstream/main       | upstream   | true    ",
    "feature          | feature/test        | origin     | false   ",
    "bugfix           | bugfix/issue-123    | origin     | false   ",
    "update           | update/dependencies | origin     | false   ",
    "custom branch    | my-feature-branch   | origin     | false   ",
    "empty branch     | ''                  | origin     | false   ",
    "main prefix      | main-backup         | origin     | false   ",
    "main word prefix | maintenance         | origin     | false   "
  })
  void testBaseLikeBranchMatch(String branchName, String remoteName, boolean expected) {
    ShellGitClient gitClient = givenGitClient();

    assertEquals(expected, gitClient.isBaseLikeBranch(branchName, remoteName));
  }

  @TableTest({
    "scenario              | branch          | defaultBranch | remoteName | expected",
    "main                  | main            | main          | origin     | true    ",
    "master                | master          | master        | origin     | true    ",
    "origin main           | origin/main     | main          | origin     | true    ",
    "upstream master       | upstream/master | master        | upstream   | true    ",
    "feature branch        | feature/test    | main          | origin     | false   ",
    "origin feature branch | origin/feature  | main          | origin     | false   ",
    "different default     | main            | master        | origin     | false   ",
    "no default            | main            |               | origin     | false   "
  })
  void testIsDefaultBranch(String branch, String defaultBranch, String remoteName, boolean expected) {
    ShellGitClient gitClient = givenGitClient();

    assertEquals(expected, gitClient.isDefaultBranch(branch, defaultBranch, remoteName));
  }

  @TableTest({
    "scenario                          | repoPath                               | remoteName",
    "get remote from upstream          | ci/git/impacted/ghub_actions_clone/git | origin    ",
    "no upstream configured for branch | ci/git/impacted/source_repo/git        | origin    ",
    "ambiguous @{upstream} argument    | ci/git/with_pack/git                   | origin    "
  })
  void testGetRemoteName(String repoPath, String remoteName) throws Exception {
    givenGitRepo(repoPath);
    ShellGitClient gitClient = givenGitClient();

    assertEquals(remoteName, gitClient.getRemoteName());
  }

  @Test
  void testDetectDefaultBranch() throws Exception {
    // given
    givenGitRepo("ci/git/impacted/source_repo/git");
    ShellGitClient gitClient = givenGitClient();
    // when
    String defaultBranch = gitClient.detectDefaultBranch("origin");
    // then
    assertEquals("master", defaultBranch);
  }

  @Test
  void testComputeBranchMetrics() throws Exception {
    // given
    givenGitRepo("ci/git/impacted/source_repo/git");
    ShellGitClient gitClient = givenGitClient();
    // when
    List<BaseBranchMetric> metrics =
        gitClient.computeBranchMetrics(singletonList("origin/master"), "feature");
    // then
    assertEquals(singletonList(new BaseBranchMetric("origin/master", 0, 1)), metrics);
  }

  @TableTest({
      "scenario          | metrics                                               | "
      + "expectedOrder              ",
      "fewer ahead first | [[main, 10, 2], [master, 15, 1], [origin/main, 5, 2]] | "
      + "[master, main, origin/main]",
      "default first     | [[main, 10, 2], [master, 15, 2], [origin/main, 5, 2]] | [main,"
      + " origin/main, master]",
      "no candidates     | []                                                    | []    "
      + "                     "
  })
  void testSortBaseBranchesCandidates(List<List<String>> metrics, List<String> expectedOrder) {
    ShellGitClient gitClient = givenGitClient();
    List<BaseBranchMetric> candidates = new ArrayList<>();
    for (List<String> metric : metrics) {
      candidates.add(
          new BaseBranchMetric(
              metric.get(0),
              Integer.parseInt(metric.get(1)),
              Integer.parseInt(metric.get(2))
          )
      );
    }
    List<String> candidateBranches = metrics
      .stream()
      .map(metric -> metric.get(0))
      .collect(toList());
    List<BaseBranchMetric> expectedMetrics = new ArrayList<>();
    for (String branch : expectedOrder) {
      expectedMetrics.add(candidates.get(candidateBranches.indexOf(branch)));
    }

    List<BaseBranchMetric> sortedMetrics =
        gitClient.sortBaseBranchCandidates(candidates, "main", "origin");

    assertEquals(expectedMetrics, sortedMetrics);
  }

  @TableTest({
      "scenario                                   | repoName           | baseBranch | "
      + "expected                                ",
      "base branch provided                       | source_repo        | master     | "
      + "15567afb8426f72157c523d49dd49c24d6fe855e",
      "base branch not provided                   | source_repo        |            | "
      + "15567afb8426f72157c523d49dd49c24d6fe855e",
      "fresh clone with remote cloned into master | new_clone          |            | "
      + "15567afb8426f72157c523d49dd49c24d6fe855e",
      "no remote clone                            | no_remote          |            |    "
      + "                                     ",
      "Github Actions style clone                 | ghub_actions_clone |            | "
      + "15567afb8426f72157c523d49dd49c24d6fe855e"
  })
  void testGetBaseBranchSha(String repoName, String baseBranch, String expected) throws Exception {
    givenGitRepos("ci/git/impacted/repo_origin", "ci/git/impacted/" + repoName);
    ShellGitClient gitClient = givenGitClient(repoName);

    assertEquals(expected, gitClient.getBaseCommitSha(baseBranch, null));
  }

  private static List<String> headCommitObjects() {
    return asList(
        HEAD_SHA,
        "c52914110869ff3999bca4837410511f17787e87",
        "cd3407343e846f6707d34b77f38e86345063d0bf",
        "e7fff9f77d05daca86a6bbec334a3304da23278b",
        "a70ad1f15bda97e2f154a0ac6577e11d55ee05d3",
        "3d02ff4958a9ef00b36b1f6e755e3e4e9c92ba5f",
        "5ba3615fbe9ae3dd4338fae6f67f013c212f83b5",
        "fd408d6995f1651a245c227d57529bf8a51ffe45"
    );
  }

  private static File findFileWithSuffix(Path directory, String suffix) throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files
        .filter(path -> path.toString().endsWith(suffix))
        .iterator()
        .next()
        .toFile();
    }
  }

  private void givenGitRepo() throws URISyntaxException, IOException {
    givenGitRepo("ci/git/with_pack/git");
  }

  private void givenGitWorktree(String resourceName) throws URISyntaxException, IOException {
    // Worktree has a .git file (not directory) that points to the actual git dir
    Path gitFile = resourcePath(resourceName + "/git");
    Path tempGitFile = tempDir.resolve(GIT_FOLDER);
    Files.copy(gitFile, tempGitFile);
  }

  private void givenGitRepo(String resourceName) throws URISyntaxException, IOException {
    Path gitFolder = resourcePath(resourceName);
    Path tempGitFolder = tempDir.resolve(GIT_FOLDER);
    copyFolder(gitFolder, tempGitFolder);
  }

  private void givenGitRepos(String... resourceDirs) throws URISyntaxException, IOException {
    for (String resourceDir : resourceDirs) {
      Path resource = resourcePath(resourceDir);
      Path gitFolder = resource.resolve("git");
      Path destFolder = tempDir.resolve(resource.getFileName());
      if (Files.isDirectory(gitFolder)) {
        // repos with git/ folder
        Path tempGitFolder = destFolder.resolve(GIT_FOLDER);
        copyFolder(gitFolder, tempGitFolder);
      } else {
        // dirs with no git/ folder, i.e. a remote
        copyFolder(resource, destFolder);
      }
    }
  }

  private ShellGitClient givenGitClient(String tempRelPath) {
    CiVisibilityMetricCollectorImpl metricCollector = mock(CiVisibilityMetricCollectorImpl.class);
    return new ShellGitClient(
        metricCollector,
        tempDir.resolve(tempRelPath).toString(),
        "25 years ago",
        10,
        GIT_COMMAND_TIMEOUT_MILLIS
    );
  }

  private ShellGitClient givenGitClient() {
    return givenGitClient("");
  }
}
