package datadog.trace.civisibility.coverage.report;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** Line and branch coverage of one source file. */
public final class LinesCoverage {
  public final BitSet coveredLines = new BitSet();
  public final BitSet executableLines = new BitSet();

  /**
   * Lines that were executed only in part: some of their instructions or branches were missed
   * (JaCoCo's "partly covered" status).
   */
  public final BitSet partiallyCoveredLines = new BitSet();

  /** Branch counts of the lines that have branches, keyed by line number. */
  public final Map<Integer, Branches> branches = new HashMap<>();

  /** Number of branches on a line, and how many of them were taken. */
  public static final class Branches {
    public final int total;
    public final int covered;

    public Branches(int total, int covered) {
      this.total = total;
      this.covered = Math.min(covered, total);
    }
  }

  /**
   * Merges the coverage of another copy of the same source file (e.g. the same file compiled into
   * two modules) into this one. Lines are OR'd. Branch counts can't be OR'd, since JaCoCo only
   * gives counts, not which branches were taken, so the larger count wins. A line fully covered in
   * either copy is not partly covered in the result.
   */
  public void merge(LinesCoverage other) {
    BitSet fullyCovered = fullyCoveredLines();
    fullyCovered.or(other.fullyCoveredLines());

    executableLines.or(other.executableLines);
    coveredLines.or(other.coveredLines);
    partiallyCoveredLines.or(other.partiallyCoveredLines);
    partiallyCoveredLines.andNot(fullyCovered);

    for (Map.Entry<Integer, Branches> e : other.branches.entrySet()) {
      branches.merge(
          e.getKey(),
          e.getValue(),
          (a, b) -> new Branches(Math.max(a.total, b.total), Math.max(a.covered, b.covered)));
    }
    for (int line = fullyCovered.nextSetBit(0);
        line >= 0;
        line = fullyCovered.nextSetBit(line + 1)) {
      Branches b = branches.get(line);
      if (b != null && b.covered < b.total) {
        branches.remove(line);
      }
      if (line == Integer.MAX_VALUE) {
        break;
      }
    }
  }

  /**
   * Returns the executable lines that are fully covered — executed and not marked partly covered.
   * Matches Datadog's Code Coverage backend, which excludes lines marked partial by LCOV BRDA
   * records from {@code covered_lines}.
   */
  public BitSet fullyCoveredLines() {
    BitSet fullyCovered = (BitSet) coveredLines.clone();
    fullyCovered.and(executableLines);
    fullyCovered.andNot(partiallyCoveredLines);
    return fullyCovered;
  }
}
