package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_JOB;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_JOB_CHECK_RUN_ID;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_PIPELINE_ID;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_REPOSITORY;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_SHA;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_URL;
import static datadog.trace.civisibility.ci.GithubActionsInfo.GHACTIONS_WORKSPACE_PATH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import datadog.trace.civisibility.ci.env.CiEnvironmentImpl;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class GithubActionsInfoTest extends CITagsProviderTest {
  private static final String WORKER_FILE_NAME = "Worker_20250115-123456-utc.log";
  // class-scoped (PER_CLASS lifecycle): only used where the diagnostics folders are never read
  @TempDir
  Path sharedTemporaryFolder;

  @Override
  String getProviderName() {
    return GithubActionsInfo.GHACTIONS_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(GHACTIONS, "true");
    map.put(GHACTIONS_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = buildRemoteGitInfoEmpty();
    map.put(GHACTIONS_SHA, REMOTE_COMMIT_SHA);
    return map;
  }

  @Test
  void testPullRequestInfoParsing() throws URISyntaxException {
    Path githubEventPath = Paths.get(getClass().getResource("/ci/github-event.json").toURI());

    env.set(GithubActionsInfo.GITHUB_BASE_REF, "base-ref");
    env.set(GithubActionsInfo.GITHUB_EVENT_PATH, githubEventPath.toString());

    PullRequestInfo pullRequestInfo =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll())).buildPullRequestInfo();

    assertEquals("base-ref", pullRequestInfo.getBaseBranch());
    assertNull(pullRequestInfo.getBaseBranchSha());
    assertEquals("52e0974c74d41160a03d59ddc73bb9f5adab054b", pullRequestInfo.getBaseBranchHeadSha());
    assertEquals(
        "df289512a51123083a8e6931dd6f57bb3883d4c4",
        pullRequestInfo.getHeadCommit().getSha()
    );
    assertEquals("1", pullRequestInfo.getPullRequestNumber());
  }

  @TableTest({
      "scenario                  | content                                               "
      + "                     | expected     ",
      "// Basic format with decimal                                                      "
      + "                                    ",
      "basic format with decimal | '{\"k\":\"check_run_id\",\"v\":55411116365.0}'        "
      + "                     | '55411116365'",
      "// Format with spaces                                                             "
      + "                                    ",
      "format with spaces        | '{\"k\" : \"check_run_id\" , \"v\" : 55411116365.0}'  "
      + "                     | '55411116365'",
      "// Integer format (no decimal)                                                    "
      + "                                    ",
      "integer format            | '{\"k\":\"check_run_id\",\"v\":55411116365}'          "
      + "                     | '55411116365'",
      "// Content with surrounding text                                                  "
      + "                                    ",
      "surrounding text          | '[2025-01-15 INFO] {\"k\":\"check_run_id\",\"v\":"
      + "12345.0} some other text' | '12345'      ",
      "// No match                                                                       "
      + "                                    ",
      "no match                  | 'some random content without check_run_id'            "
      + "                     |              ",
      "// Empty content                                                                  "
      + "                                    ",
      "empty content             | ''                                                    "
      + "                     |              ",
      "// Malformed JSON (no match)                                                      "
      + "                                    ",
      "malformed JSON            | '{\"k\":\"check_run_id\"}'                            "
      + "                     |              "
  })
  // line breaks cannot appear inside a table cell, so they come from a method source
  @MethodSource("testParseCheckRunIdFromContentArguments")
  void testParseCheckRunIdFromContent(String content, String expected) {
    GithubActionsInfo info = new GithubActionsInfo(
        new CiEnvironmentImpl(emptyMap()),
        sharedTemporaryFolder,
        sharedTemporaryFolder
    );

    assertEquals(expected, info.parseCheckRunIdFromContent(content));
  }

  static Stream<Arguments> testParseCheckRunIdFromContentArguments() {
    // Multiple entries - should return the last one
    return Stream.of(
        arguments(
            named(
                "multiple entries",
                "{\"k\":\"check_run_id\",\"v\":111.0}\n{\"k\":\"check_run_id\",\"v\":222.0}"
            ),
            "222"
        )
    );
  }

  @Test
  void testJobIdFromEnvironmentVariableTakesPrecedence(@TempDir Path temporaryFolder)
      throws IOException {
    setGithubActionsEnvironment("abc123");
    env.set(GHACTIONS_JOB_CHECK_RUN_ID, "99999");
    // Create a diagnostics directory with a worker file (should be ignored)
    Path diagDir = Files.createDirectories(temporaryFolder.resolve("diag"));
    Path workerFile = diagDir.resolve(WORKER_FILE_NAME);
    Files.write(workerFile, "{\"k\":\"check_run_id\",\"v\":11111.0}".getBytes(UTF_8));

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), diagDir, temporaryFolder);
    CIInfo ciInfo = info.buildCIInfo();

    assertEquals("99999", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/actions/runs/12345/job/99999", ciInfo.getCiJobUrl());
    assertEquals("build", ciInfo.getCiJobName());
  }

  @Test
  void testJobIdFromDiagnosticsFileWhenEnvVarNotSet(@TempDir Path temporaryFolder)
      throws IOException {
    setGithubActionsEnvironment("abc123");
    // No JOB_CHECK_RUN_ID env var set
    // Create a diagnostics directory with a worker file
    Path diagDir = Files.createDirectories(temporaryFolder.resolve("diag"));
    Path workerFile = diagDir.resolve(WORKER_FILE_NAME);
    Files.write(
        workerFile,
        "[2025-01-15 INFO] {\"job\":{\"d\":[{\"k\":\"check_run_id\",\"v\":77777.0}]}}".getBytes(
            UTF_8
        )
    );

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), diagDir, temporaryFolder);
    CIInfo ciInfo = info.buildCIInfo();

    assertEquals("77777", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/actions/runs/12345/job/77777", ciInfo.getCiJobUrl());
    assertEquals("build", ciInfo.getCiJobName());
  }

  @Test
  void testFallbackToCachedDiagnosticsDirectory(@TempDir Path temporaryFolder) throws IOException {
    setGithubActionsEnvironment("abc123");
    // Create only the cached diagnostics directory (primary doesn't exist)
    Path cachedDiagDir = Files.createDirectories(temporaryFolder.resolve("cached_diag"));
    Path workerFile = cachedDiagDir.resolve(WORKER_FILE_NAME);
    Files.write(workerFile, "{\"k\":\"check_run_id\",\"v\":88888.0}".getBytes(UTF_8));
    // Use a non-existent path for primary diag dir
    Path nonExistentDir = temporaryFolder.resolve("non_existent");

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), nonExistentDir, cachedDiagDir);
    CIInfo ciInfo = info.buildCIInfo();

    assertEquals("88888", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/actions/runs/12345/job/88888", ciInfo.getCiJobUrl());
  }

  @Test
  void testFallbackToCommitBasedUrlWhenNoJobIdAvailable(@TempDir Path temporaryFolder) {
    setGithubActionsEnvironment("abc123def456");
    // No JOB_CHECK_RUN_ID env var and no diagnostics files
    // Use non-existent directories
    Path nonExistentDir1 = temporaryFolder.resolve("non_existent1");
    Path nonExistentDir2 = temporaryFolder.resolve("non_existent2");

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), nonExistentDir1, nonExistentDir2);
    CIInfo ciInfo = info.buildCIInfo();

    assertEquals("build", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/commit/abc123def456/checks", ciInfo.getCiJobUrl());
    assertEquals("build", ciInfo.getCiJobName());
  }

  @Test
  void testEmptyDiagnosticsDirectory(@TempDir Path temporaryFolder) throws IOException {
    setGithubActionsEnvironment("abc123");
    // Create empty diagnostics directory (no worker files)
    Path diagDir = Files.createDirectories(temporaryFolder.resolve("diag"));

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), diagDir, temporaryFolder);
    CIInfo ciInfo = info.buildCIInfo();
    // Falls back to GITHUB_JOB for job ID
    assertEquals("build", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/commit/abc123/checks", ciInfo.getCiJobUrl());
  }

  @Test
  void testWorkerFileWithoutCheckRunId(@TempDir Path temporaryFolder) throws IOException {
    setGithubActionsEnvironment("abc123");
    // Create diagnostics directory with worker file that lacks check_run_id
    Path diagDir = Files.createDirectories(temporaryFolder.resolve("diag"));
    Path workerFile = diagDir.resolve(WORKER_FILE_NAME);
    Files.write(
        workerFile,
        "[2025-01-15 INFO] Some log content without the expected JSON".getBytes(UTF_8)
    );

    GithubActionsInfo info =
        new GithubActionsInfo(new CiEnvironmentImpl(env.getAll()), diagDir, temporaryFolder);
    CIInfo ciInfo = info.buildCIInfo();

    assertEquals("build", ciInfo.getCiJobId());
    assertEquals("https://github.com/owner/repo/commit/abc123/checks", ciInfo.getCiJobUrl());
  }

  private void setGithubActionsEnvironment(String sha) {
    env.set(GHACTIONS, "true");
    env.set(GHACTIONS_URL, "https://github.com");
    env.set(GHACTIONS_REPOSITORY, "owner/repo");
    env.set(GHACTIONS_PIPELINE_ID, "12345");
    env.set(GHACTIONS_JOB, "build");
    env.set(GHACTIONS_SHA, sha);
  }
}
