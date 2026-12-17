package datadog.trace.civisibility.coverage.line;

import datadog.trace.civisibility.coverage.file.instrumentation.CoverageUtils;
import java.util.BitSet;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ICoverageVisitor;
import org.jacoco.core.analysis.IMethodCoverage;

public class SourceAnalyzer implements ICoverageVisitor {

  private final BitSet coveredLines;
  private final boolean excludeConstructors;
  private boolean hasCoveredMethods;

  public SourceAnalyzer(BitSet coveredLines) {
    this(coveredLines, false);
  }

  public SourceAnalyzer(BitSet coveredLines, boolean excludeConstructors) {
    this.coveredLines = coveredLines;
    this.excludeConstructors = excludeConstructors;
  }

  public boolean hasCoveredMethods() {
    return hasCoveredMethods;
  }

  @Override
  public void visitCoverage(IClassCoverage coverage) {
    if (coverage.isNoMatch()) {
      // Preserve file coverage when recorded probes cannot be matched to class bytes.
      hasCoveredMethods = true;
      return;
    }

    if (!excludeConstructors) {
      hasCoveredMethods = true;
      int firstLine = coverage.getFirstLine();
      if (firstLine == -1) {
        return;
      }

      int lastLine = coverage.getLastLine();

      for (int line = firstLine; line <= lastLine; line++) {
        if (coverage.getLine(line).getStatus() >= ICounter.FULLY_COVERED) {
          coveredLines.set(line);
        }
      }
      return;
    }

    for (IMethodCoverage method : coverage.getMethods()) {
      if (CoverageUtils.isConstructorOrInitializer(method.getName())) {
        continue;
      }
      if (method.getInstructionCounter().getCoveredCount() == 0) {
        continue;
      }
      hasCoveredMethods = true;
      int firstLine = method.getFirstLine();
      if (firstLine == -1) {
        continue;
      }
      int lastLine = method.getLastLine();
      for (int line = firstLine; line <= lastLine; line++) {
        if (method.getLine(line).getStatus() >= ICounter.FULLY_COVERED) {
          coveredLines.set(line);
        }
      }
    }
  }
}
