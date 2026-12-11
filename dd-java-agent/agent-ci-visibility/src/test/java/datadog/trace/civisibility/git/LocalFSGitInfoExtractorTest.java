package datadog.trace.civisibility.git;

import static datadog.trace.civisibility.TestUtils.readResource;
import static datadog.trace.civisibility.TestUtils.resourcePath;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.GitInfo;
import datadog.trace.api.git.PersonInfo;
import java.io.IOException;
import java.net.URISyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.converter.ArgumentConversionException;
import org.junit.jupiter.params.converter.ConvertWith;
import org.junit.jupiter.params.converter.TypedArgumentConverter;
import org.tabletest.junit.TableTest;

class LocalFSGitInfoExtractorTest {

  private static final String SOME_REPO_URL = "https://some-host/some-user/some-repo.git";

  private static final String DOTNET_REPO_URL = "git@github.com:DataDog/dd-trace-dotnet.git";

  private static final String COMMIT_MESSAGE = "This is a commit message\n";

  private static final GitInfo GIT_INFO_NO_COMMITS =
      new GitInfo(SOME_REPO_URL, "master", null, CommitInfo.NOOP);

  private static final GitInfo GIT_INFO_ONE_COMMIT =
      new GitInfo(
          SOME_REPO_URL,
          "master",
          null,
          new CommitInfo(
              "0797c248e019314fc1d91a483e859b32f4509953",
              new PersonInfo("John Doe", "john@doe.com", 1613137668000L, 60),
              new PersonInfo("Jane Doe", "jane@doe.com", 1613137724000L, 60),
              COMMIT_MESSAGE));

  private static final GitInfo GIT_INFO_ONE_COMMIT_NO_REF =
      new GitInfo(
          SOME_REPO_URL,
          null,
          null,
          new CommitInfo(
              "0797c248e019314fc1d91a483e859b32f4509953",
              new PersonInfo("John Doe", "john@doe.com", 1613137668000L, 60),
              new PersonInfo("Jane Doe", "jane@doe.com", 1613137724000L, 60),
              COMMIT_MESSAGE));

  private static final GitInfo GIT_INFO_ONE_TAG =
      new GitInfo(
          SOME_REPO_URL,
          null,
          "1.0",
          new CommitInfo(
              "643f93d12768105fa9bd1a548c767c4ea11f75d7",
              new PersonInfo("John Doe", "john@doe.com", 1613138422000L, 60),
              new PersonInfo("Jane Doe", "jane@doe.com", 1613138422000L, 60),
              COMMIT_MESSAGE));

  private static final GitInfo GIT_INFO_EMPTY_PACK =
      new GitInfo(DOTNET_REPO_URL, "master", null, CommitInfo.NOOP);

  @TableTest({
    "scenario             | gitFolder                       | expectedGitInfo  ",
    "null folder          |                                 | NOOP             ",
    "empty folder         | ''                              | NOOP             ",
    "no commits           | ci/git/no_commits/git           | NO_COMMITS       ",
    "with commits         | ci/git/with_commits/git         | ONE_COMMIT       ",
    "with commits no refs | ci/git/with_commits_no_refs/git | ONE_COMMIT_NO_REF",
    "with tag             | ci/git/with_tag/git             | ONE_TAG          ",
    "with empty pack      | ci/git/with_empty_pack/git      | EMPTY_PACK       ",
    "with pack            | ci/git/with_pack/git            | PACK             "
  })
  void testGitInfoExtractionForLocalFs(
      String gitFolder, @ConvertWith(GitInfoConverter.class) GitInfo expectedGitInfo)
      throws URISyntaxException {
    // setup
    LocalFSGitInfoExtractor sut = new LocalFSGitInfoExtractor();

    // when
    GitInfo gitInfo = sut.headCommit(resolveIfPresent(gitFolder));

    // then
    assertEquals(expectedGitInfo, gitInfo);
  }

  @Test
  void testExtractCorrectGitInfoWithComplexCommitObject() throws IOException {
    // setup
    byte[] commitBytes = readResource("ci/git/complex_commit_object.txt").getBytes(UTF_8);
    LocalFSGitInfoExtractor sut = new LocalFSGitInfoExtractor();

    // when
    PersonInfo author = sut.getAuthor(commitBytes);
    PersonInfo committer = sut.getCommitter(commitBytes);
    String fullMessage = sut.getFullMessage(commitBytes);

    // then
    assertEquals(new PersonInfo("A U Thor", "author@xample.com", 0L, 0), author);
    assertEquals(new PersonInfo("A U Thor", "committer@xample.com", 0L, 0), committer);
    assertEquals("commit message", fullMessage);
  }

  @Test
  void testCorrectBehaviourIfCommitInfoIsMalformed() {
    // setup
    byte[] malformedCommitBytes = new byte[0];
    LocalFSGitInfoExtractor sut = new LocalFSGitInfoExtractor();

    // when
    PersonInfo author = sut.getAuthor(malformedCommitBytes);
    PersonInfo committer = sut.getCommitter(malformedCommitBytes);
    String fullMessage = sut.getFullMessage(malformedCommitBytes);

    // then
    assertEquals(PersonInfo.NOOP, author);
    assertEquals(PersonInfo.NOOP, committer);
    assertNull(fullMessage);
  }

  @TableTest({
    "scenario     | gitFolder                            | expectedRepositoryURL                      ",
    "origin       | ci/git/with_repo_config              | https://some-host/user/repository.git      ",
    "other origin | ci/git/with_repo_config_other_origin | https://some-host/user/other_repository.git"
  })
  void testRepositoryUrlWithDifferentRemotes(String gitFolder, String expectedRepositoryURL)
      throws URISyntaxException {
    // setup
    LocalFSGitInfoExtractor sut = new LocalFSGitInfoExtractor();

    // when
    GitInfo gitInfo = sut.headCommit(resourcePath(gitFolder).toString());

    // then
    assertEquals(expectedRepositoryURL, gitInfo.getRepositoryURL());
  }

  private String resolveIfPresent(String workspace) throws URISyntaxException {
    return workspace == null || workspace.isEmpty()
        ? workspace
        : resourcePath(workspace).toString();
  }

  private static GitInfo gitInfoPack() {
    try {
      return new GitInfo(
          DOTNET_REPO_URL,
          "master",
          null,
          new CommitInfo(
              "5b6f3a6dab5972d73a56dff737bd08d995255c08",
              new PersonInfo("Tony Redondo", "tony.redondo@datadoghq.com", 1614364333000L, 60),
              new PersonInfo("GitHub", "noreply@github.com", 1614364333000L, 60),
              readResource("ci/git/with_pack_commit_message.txt")));
    } catch (IOException e) {
      throw new ArgumentConversionException("Cannot load expected commit message", e);
    }
  }

  /** Resolves an expected {@link GitInfo} from its constant name. */
  static class GitInfoConverter extends TypedArgumentConverter<String, GitInfo> {
    GitInfoConverter() {
      super(String.class, GitInfo.class);
    }

    @Override
    protected GitInfo convert(String source) {
      switch (source) {
        case "NOOP":
          return GitInfo.NOOP;
        case "NO_COMMITS":
          return GIT_INFO_NO_COMMITS;
        case "ONE_COMMIT":
          return GIT_INFO_ONE_COMMIT;
        case "ONE_COMMIT_NO_REF":
          return GIT_INFO_ONE_COMMIT_NO_REF;
        case "ONE_TAG":
          return GIT_INFO_ONE_TAG;
        case "EMPTY_PACK":
          return GIT_INFO_EMPTY_PACK;
        case "PACK":
          return gitInfoPack();
        default:
          throw new ArgumentConversionException("Unknown expected git info: " + source);
      }
    }
  }
}
