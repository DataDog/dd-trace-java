package datadog.trace.civisibility.git.tree;

import static datadog.trace.civisibility.TestUtils.linesByPath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.civisibility.diff.LineDiff;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.tabletest.junit.TableTest;

class GitDiffParserTest {
  @TableTest({
      "scenario        | filename            | expectedLines                             "
      + "                                                                                  "
      + "                                                                          ",
      "git diff        | git-diff.txt        | [java/maven-junit4/pom.xml: [10], "
      + "java/maven-junit5/pom.xml: [14, 41]]                                              "
      + "                                                                                  ",
      "larger git diff | larger-git-diff.txt | [java/maven-junit5/pom.xml: [14, 41], "
      + "java/maven-junit5/module-a/pom.xml: [8, 9, 10, 13, 14, 15, 20, 21, 22, 27, 28, 36,"
      + " 40], java/maven-junit5/module-b/pom.xml: [], java/maven-junit4/pom.xml: [10]]"
  })
  void testGitDiffParsing(String filename, Map<String, List<Integer>> expectedLines)
      throws IOException {
    // when
    LineDiff diff;
    try (InputStream gitDiff = GitDiffParserTest.class.getResourceAsStream(filename)) {
      diff = GitDiffParser.parse(gitDiff);
    }
    // then
    assertEquals(linesByPath(expectedLines), diff.getLinesByRelativePath());
  }
}
