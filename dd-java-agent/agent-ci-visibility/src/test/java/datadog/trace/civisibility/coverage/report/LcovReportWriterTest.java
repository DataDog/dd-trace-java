package datadog.trace.civisibility.coverage.report;

import static datadog.trace.civisibility.TestUtils.bitset;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        "SF:src/Foo.java\n"
            + "DA:1,1\n"
            + "DA:2,0\n"
            + "DA:3,1\n"
            + "LH:2\n"
            + "LF:3\n"
            + "end_of_record\n",
        LcovReportWriter.toString(coverage));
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
    assertEquals(
        "SF:empty.java\n" + "LH:0\n" + "LF:0\n" + "end_of_record\n",
        LcovReportWriter.toString(coverage));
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
        "SF:X.java\n" + "DA:1,0\n" + "DA:2,0\n" + "LH:0\n" + "LF:2\n" + "end_of_record\n",
        LcovReportWriter.toString(coverage));
  }

  @Test
  void noExecutableLinesEvenIfCoveredBitsExistProducesNoDAAndZeroLFAndLH() {
    // given
    LinesCoverage linesCoverage = linesCoverage(new BitSet(), bitset(1, 2));
    Map<String, LinesCoverage> coverage = singletonMap("Y.java", linesCoverage);

    // expect
    assertEquals(
        "SF:Y.java\n" + "LH:0\n" + "LF:0\n" + "end_of_record\n",
        LcovReportWriter.toString(coverage));
  }

  private static LinesCoverage linesCoverage(BitSet executableLines, BitSet coveredLines) {
    LinesCoverage linesCoverage = new LinesCoverage();
    linesCoverage.executableLines.or(executableLines);
    linesCoverage.coveredLines.or(coveredLines);
    return linesCoverage;
  }
}
