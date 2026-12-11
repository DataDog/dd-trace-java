package datadog.trace.civisibility.coverage.report;

import static datadog.trace.civisibility.TestUtils.bitset;
import static datadog.trace.civisibility.TestUtils.readResource;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LcovReportWriterTest {
  @Test
  void emptyMapProducesEmptyOutput() {
    assertEquals("", LcovReportWriter.toString(emptyMap()));
  }

  @Test
  void singleFileWithExecutableAndCoveredLines() {
    // given
    LinesCoverage linesCoverage = linesCoverage(bitset(1, 2, 3), bitset(1, 3));
    Map<String, LinesCoverage> coverage = singletonMap("src/Foo.java", linesCoverage);
    // expect
    assertEquals(
        "SF:src/Foo.java\nDA:1,1\nDA:2,0\nDA:3,1\nLH:2\nLF:3\nend_of_record\n",
        LcovReportWriter.toString(coverage)
    );
  }

  @Test
  void ignoresBit0InBothSetsAndHandlesVeryLargeLines() {
    // given
    LinesCoverage linesCoverage = linesCoverage(bitset(0, 2, 10000), bitset(0, 2, 10000));
    Map<String, LinesCoverage> coverage = singletonMap("a.java", linesCoverage);
    // when
    String out = LcovReportWriter.toString(coverage);
    // then
    assertTrue(out.contains("SF:a.java\n"));
    assertTrue(out.contains("DA:2,1\n"));
    assertTrue(out.contains("DA:10000,1\n"));
    assertFalse(out.contains("DA:0,"));
    assertTrue(out.contains("LH:2\n"));
    assertTrue(out.contains("LF:2\n"));
  }

  @Test
  void multipleFilesAreSortedAndLinesWithinAFileAreSorted() {
    // given
    LinesCoverage coverageA = linesCoverage(bitset(2, 5), bitset(5));
    LinesCoverage coverageZ = linesCoverage(bitset(1), bitset(1));
    // insertion order is the reverse of the expected output order
    Map<String, LinesCoverage> coverage = new LinkedHashMap<>();
    coverage.put("z/FileZ.java", coverageZ);
    coverage.put("a/FileA.java", coverageA);
    // when
    String out = LcovReportWriter.toString(coverage);
    // then: files sorted: a/... then z/...
    int indexA = out.indexOf("SF:a/FileA.java\n");
    int indexZ = out.indexOf("SF:z/FileZ.java\n");
    assertTrue(indexA >= 0);
    assertTrue(indexZ > indexA);
    // and: lines sorted within a/FileA.java (2 then 5) with correct hit counts
    String blockA = out.substring(indexA, indexZ);
    int indexLine2 = blockA.indexOf("DA:2,0\n");
    assertTrue(indexLine2 >= 0);
    assertTrue(blockA.indexOf("DA:5,1\n") > indexLine2);
  }

  @Test
  void nullLinesCoverageIsTreatedAsEmpty() {
    // given
    Map<String, LinesCoverage> coverage = singletonMap("empty.java", null);
    // expect
    assertEquals("SF:empty.java\nLH:0\nLF:0\nend_of_record\n", LcovReportWriter.toString(coverage));
  }

  @Test
  void skipsEmptyOrNullPathEntries() {
    // given
    LinesCoverage linesCoverage = linesCoverage(bitset(1), bitset(1));
    Map<String, LinesCoverage> coverage = new HashMap<>();
    coverage.put("", linesCoverage);
    coverage.put(null, linesCoverage);
    // expect
    assertEquals("", LcovReportWriter.toString(coverage));
  }

  @Test
  void coveredLinesOutsideExecutableSetAreIgnoredInDAAndLH() {
    // given
    // covered line 3 is not executable -> ignored
    LinesCoverage linesCoverage = linesCoverage(bitset(1, 2), bitset(3));
    Map<String, LinesCoverage> coverage = singletonMap("X.java", linesCoverage);
    // expect
    assertEquals(
        "SF:X.java\nDA:1,0\nDA:2,0\nLH:0\nLF:2\nend_of_record\n",
        LcovReportWriter.toString(coverage)
    );
  }

  @Test
  void noExecutableLinesEvenIfCoveredBitsExistProducesNoDAAndZeroLFAndLH() {
    // given
    LinesCoverage linesCoverage = linesCoverage(new BitSet(), bitset(1, 2));
    Map<String, LinesCoverage> coverage = singletonMap("Y.java", linesCoverage);
    // expect
    assertEquals("SF:Y.java\nLH:0\nLF:0\nend_of_record\n", LcovReportWriter.toString(coverage));
  }

  @Test
  void writesBranchDataForLinesWithBranches() throws IOException {
    // given: line 2 has 2 of 4 branches taken, line 3 has 2 branches and was never executed
    LinesCoverage linesCoverage = linesCoverage(bitset(1, 2, 3), bitset(1, 2));
    linesCoverage.partiallyCoveredLines.set(2);
    linesCoverage.branches.put(2, new LinesCoverage.Branches(4, 2));
    linesCoverage.branches.put(3, new LinesCoverage.Branches(2, 0));
    Map<String, LinesCoverage> coverage = singletonMap("B.java", linesCoverage);
    // expect
    assertEquals(expectedReport("branches.lcov"), LcovReportWriter.toString(coverage));
  }

  @Test
  void fullyTakenBranchesAreNotPartial() throws IOException {
    LinesCoverage linesCoverage = linesCoverage(bitset(1), bitset(1));
    linesCoverage.branches.put(1, new LinesCoverage.Branches(2, 2));

    assertEquals(
        expectedReport("fully-taken-branches.lcov"),
        LcovReportWriter.toString(singletonMap("C.java", linesCoverage))
    );
  }

  @Test
  void partlyCoveredLineWithoutMixedBranchesGetsAnExceptionBlock() throws IOException {
    // line 1: some instructions missed, no branches; line 2: all branches taken, but some
    // instructions missed; line 3: executed, its branches none taken
    LinesCoverage linesCoverage = linesCoverage(bitset(1, 2, 3), bitset(1, 2, 3));
    linesCoverage.partiallyCoveredLines.or(bitset(1, 2, 3));
    linesCoverage.branches.put(2, new LinesCoverage.Branches(2, 2));
    linesCoverage.branches.put(3, new LinesCoverage.Branches(2, 0));

    assertEquals(
        expectedReport("partly-covered-exception-block.lcov"),
        LcovReportWriter.toString(singletonMap("D.java", linesCoverage))
    );
  }

  @Test
  void partlyCoveredLineWithoutBranchesEmitsBranchTotals() throws IOException {
    LinesCoverage linesCoverage = linesCoverage(bitset(1), bitset(1));
    linesCoverage.partiallyCoveredLines.set(1);

    assertEquals(
        expectedReport("partly-covered-exception-block-only.lcov"),
        LcovReportWriter.toString(singletonMap("E.java", linesCoverage))
    );
  }

  @Test
  void mergeOrsLinesAndKeepsTheLargerBranchCount() {
    LinesCoverage first = linesCoverage(bitset(1, 2, 3), bitset(1, 2));
    first.partiallyCoveredLines.set(2);
    first.branches.put(2, new LinesCoverage.Branches(2, 1));
    LinesCoverage second = linesCoverage(bitset(1, 2, 3, 4), bitset(2, 3));
    second.branches.put(2, new LinesCoverage.Branches(2, 2));

    first.merge(second);

    assertEquals(bitset(1, 2, 3, 4), first.executableLines);
    assertEquals(bitset(1, 2, 3), first.coveredLines);
    // line 2 is fully covered in the second copy
    assertEquals(new BitSet(), first.partiallyCoveredLines);
    assertEquals(2, first.branches.get(2).covered);
  }

  @Test
  void fullyCoveredLinesExcludesPartialAndNonExecutableLines() {
    LinesCoverage linesCoverage = linesCoverage(bitset(1, 2, 3), bitset(1, 2, 4));
    linesCoverage.partiallyCoveredLines.set(2);
    // line 1: executable and fully covered; line 2: partly covered; line 3: uncovered; line 4:
    // covered but not executable
    assertEquals(bitset(1), linesCoverage.fullyCoveredLines());
  }

  @Test
  void fullyCoveredMergedLineSuppressesIncompleteBranchesInReport() {
    LinesCoverage first = linesCoverage(bitset(1, 2), bitset(1, 2));
    first.partiallyCoveredLines.set(2);
    first.branches.put(2, new LinesCoverage.Branches(4, 2));
    LinesCoverage second = linesCoverage(bitset(1, 2), bitset(2));

    first.merge(second);

    assertEquals(bitset(1, 2), first.fullyCoveredLines());
    assertEquals(new BitSet(), first.partiallyCoveredLines);
    String report = LcovReportWriter.toString(singletonMap("M.java", first));
    assertFalse(report.contains("BRDA:2,"), report);
    assertTrue(report.contains("DA:2,1\n"), report);
  }

  @Test
  void sharedSourceBranchCoverageIsIndependentOfMergeOrder() {
    // Three copies of one line: two fully covered (2/2 branches) and one partly covered (2/4).
    // Every merge order must produce identical fully-covered lines and identical LCOV output.
    LinesCoverage fullFirst = mergeCopies(
        fullLineWithBranches(2, 2),
        fullLineWithBranches(2, 2),
        partialLineWithBranches(4, 2)
    );
    LinesCoverage partialFirst = mergeCopies(
        partialLineWithBranches(4, 2),
        fullLineWithBranches(2, 2),
        fullLineWithBranches(2, 2)
    );
    LinesCoverage partialMiddle = mergeCopies(
        fullLineWithBranches(2, 2),
        partialLineWithBranches(4, 2),
        fullLineWithBranches(2, 2)
    );

    assertEquals(bitset(2), fullFirst.fullyCoveredLines());
    assertEquals(fullFirst.fullyCoveredLines(), partialFirst.fullyCoveredLines());
    assertEquals(fullFirst.fullyCoveredLines(), partialMiddle.fullyCoveredLines());

    String reportFullFirst = LcovReportWriter.toString(singletonMap("M.java", fullFirst));
    String reportPartialFirst = LcovReportWriter.toString(singletonMap("M.java", partialFirst));
    String reportPartialMiddle = LcovReportWriter.toString(singletonMap("M.java", partialMiddle));

    assertEquals(reportFullFirst, reportPartialFirst);
    assertEquals(reportFullFirst, reportPartialMiddle);
    assertFalse(reportFullFirst.contains("BRDA:2,"), reportFullFirst);
    assertTrue(reportFullFirst.contains("DA:2,1\n"), reportFullFirst);
  }

  private static LinesCoverage fullLineWithBranches(int total, int covered) {
    LinesCoverage lc = linesCoverage(bitset(2), bitset(2));
    lc.branches.put(2, new LinesCoverage.Branches(total, covered));
    return lc;
  }

  private static LinesCoverage partialLineWithBranches(int total, int covered) {
    LinesCoverage lc = fullLineWithBranches(total, covered);
    lc.partiallyCoveredLines.set(2);
    return lc;
  }

  private static LinesCoverage mergeCopies(LinesCoverage first, LinesCoverage... rest) {
    for (LinesCoverage other : rest) {
      first.merge(other);
    }
    return first;
  }

  private static LinesCoverage linesCoverage(BitSet executableLines, BitSet coveredLines) {
    LinesCoverage linesCoverage = new LinesCoverage();
    linesCoverage.executableLines.or(executableLines);
    linesCoverage.coveredLines.or(coveredLines);
    return linesCoverage;
  }

  private static String expectedReport(String fixtureName) throws IOException {
    return readResource(LcovReportWriterTest.class, "lcov-report-writer/" + fixtureName);
  }
}
