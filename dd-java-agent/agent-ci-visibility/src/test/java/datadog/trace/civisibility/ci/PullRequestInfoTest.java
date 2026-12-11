package datadog.trace.civisibility.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import datadog.trace.api.git.CommitInfo;
import datadog.trace.api.git.PersonInfo;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class PullRequestInfoTest {
  private static final PersonInfo PERSON_A = new PersonInfo("nameA", "emailA", "dateA");
  private static final PersonInfo PERSON_B = new PersonInfo("nameB", "emailB", "dateB");
  private static final PersonInfo EMPTY_PERSON = new PersonInfo(null, null, null);
  private static final String SHA_A = "shaA";
  private static final String SHA_B = "shaB";
  private static final CommitInfo COMMIT_A = new CommitInfo(SHA_A, PERSON_A, PERSON_A, "msgA");
  private static final CommitInfo COMMIT_B = new CommitInfo(SHA_B, PERSON_B, PERSON_B, "msgB");
  private static final CommitInfo EMPTY_COMMIT =
      new CommitInfo(null, EMPTY_PERSON, EMPTY_PERSON, null);

  @TypeConverter
  public static CommitInfo toCommitInfo(String name) {
    switch (name) {
      case "COMMIT_A":
        return COMMIT_A;
      case "COMMIT_B":
        return COMMIT_B;
      case "EMPTY_COMMIT":
        return EMPTY_COMMIT;
      default:
        throw new IllegalArgumentException("Unknown commit: " + name);
    }
  }

  @TableTest({
      "scenario          | baseBranch | baseBranchSha | baseBranchHeadSha | headCommit   "
      + "| pullRequestNumber | empty",
      "all null          |            |               |                   | EMPTY_COMMIT "
      + "|                   | true ",
      "empty strings     | ''         | ''            |                   | EMPTY_COMMIT "
      + "| ''                | true ",
      "commit and number |            | ''            |                   | COMMIT_A     "
      + "| '42'              | false",
      "all set           | branch     | baseSha       | shaA              | COMMIT_A     "
      + "| '42'              | false"
  })
  void testIsEmpty(
      String baseBranch,
      String baseBranchSha,
      String baseBranchHeadSha,
      CommitInfo headCommit,
      String pullRequestNumber,
      boolean empty
  ) {
    PullRequestInfo info = new PullRequestInfo(
        baseBranch,
        baseBranchSha,
        baseBranchHeadSha,
        headCommit,
        pullRequestNumber
    );

    assertEquals(empty, info.isEmpty());
  }

  @TableTest({
      "scenario         | baseBranch | baseBranchSha | baseBranchHeadSha | headCommit   "
      + "| pullRequestNumber | complete",
      "all null         |            |               |                   | EMPTY_COMMIT "
      + "|                   | false   ",
      "empty strings    | ''         | ''            |                   | EMPTY_COMMIT "
      + "| ''                | false   ",
      "missing base sha | branch     | ''            |                   | COMMIT_A     "
      + "| '42'              | false   ",
      "all set          | branch     | baseSha       | shaA              | COMMIT_A     "
      + "| '42'              | true    "
  })
  void testIsComplete(
      String baseBranch,
      String baseBranchSha,
      String baseBranchHeadSha,
      CommitInfo headCommit,
      String pullRequestNumber,
      boolean complete
  ) {
    PullRequestInfo info = new PullRequestInfo(
        baseBranch,
        baseBranchSha,
        baseBranchHeadSha,
        headCommit,
        pullRequestNumber
    );

    assertEquals(complete, info.isComplete());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("testInfoCoalesceArguments")
  void testInfoCoalesce(
      String description,
      PullRequestInfo infoA,
      PullRequestInfo infoB,
      PullRequestInfo result
  ) {
    assertEquals(result, PullRequestInfo.coalesce(infoA, infoB));
  }

  static Stream<Arguments> testInfoCoalesceArguments() {
    return Stream.of(
        arguments(
            "first info complete",
            new PullRequestInfo("branchA", "baseShaA", SHA_A, COMMIT_A, "42"),
            new PullRequestInfo("branchB", "baseShaB", SHA_B, COMMIT_B, "28"),
            new PullRequestInfo("branchA", "baseShaA", SHA_A, COMMIT_A, "42")
        ),
        arguments(
            "first info empty",
            new PullRequestInfo(null, null, null, EMPTY_COMMIT, null),
            new PullRequestInfo("branchB", "baseShaB", SHA_B, COMMIT_B, "28"),
            new PullRequestInfo("branchB", "baseShaB", SHA_B, COMMIT_B, "28")
        ),
        arguments(
            "fields merged from both",
            new PullRequestInfo("branchA", null, SHA_A, EMPTY_COMMIT, "42"),
            new PullRequestInfo("branchB", "baseShaB", null, COMMIT_B, null),
            new PullRequestInfo("branchA", "baseShaB", SHA_A, COMMIT_B, "42")
        ),
        arguments(
            "second info empty",
            new PullRequestInfo("branchA", null, null, EMPTY_COMMIT, "42"),
            new PullRequestInfo(null, null, null, EMPTY_COMMIT, null),
            new PullRequestInfo("branchA", null, null, EMPTY_COMMIT, "42")
        )
    );
  }
}
