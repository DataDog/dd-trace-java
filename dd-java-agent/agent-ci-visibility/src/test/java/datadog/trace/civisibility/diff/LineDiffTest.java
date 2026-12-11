package datadog.trace.civisibility.diff;

import static datadog.trace.civisibility.TestUtils.linesByPath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import org.tabletest.junit.TableTest;

class LineDiffTest {
  @TableTest({
      "scenario                                   | lines                                "
      + " | path   | intervalStart | intervalEnd | result",
      "unknown path, whole file                   | [path: [10]]                         "
      + " | path-b | 0             | 9999        | false ",
      "unknown path, changed line                 | [path: [10]]                         "
      + " | path-b | 10            | 10          | false ",
      "whole file                                 | [path: [10]]                         "
      + " | path   | 0             | 9999        | true  ",
      "exact changed line                         | [path: [10]]                         "
      + " | path   | 10            | 10          | true  ",
      "line before change                         | [path: [10]]                         "
      + " | path   | 9             | 9           | false ",
      "line after change                          | [path: [10]]                         "
      + " | path   | 11            | 11          | false ",
      "interval around change                     | [path: [10]]                         "
      + " | path   | 9             | 11          | true  ",
      "sparse changes, interval overlapping start | [path: [10, 11, 13]]                 "
      + " | path   | 9             | 11          | true  ",
      "sparse changes, gap line                   | [path: [10, 11, 13]]                 "
      + " | path   | 12            | 12          | false ",
      "sparse changes, interval overlapping end   | [path: [10, 11, 13]]                 "
      + " | path   | 12            | 14          | true  ",
      "sparse changes, interval around all        | [path: [10, 11, 13]]                 "
      + " | path   | 9             | 14          | true  ",
      "contiguous changes, overlapping start      | [path: [10, 11, 12, 13]]             "
      + " | path   | 9             | 11          | true  ",
      "contiguous changes, interval around all    | [path: [10, 11, 12, 13]]             "
      + " | path   | 9             | 14          | true  ",
      "contiguous changes, interval inside        | [path: [10, 11, 12, 13]]             "
      + " | path   | 11            | 12          | true  ",
      "contiguous changes, overlapping end        | [path: [10, 11, 12, 13]]             "
      + " | path   | 12            | 14          | true  ",
      "second path without changes                | [path: [10, 11, 12, 13], path-b: []] "
      + " | path-b | 0             | 9999        | false ",
      "second path with change, whole file        | [path: [10, 11, 12, 13], path-b: [8]]"
      + " | path-b | 0             | 9999        | true  ",
      "second path with change, overlapping end   | [path: [10, 11, 12, 13], path-b: [8]]"
      + " | path-b | 7             | 8           | true  "
  })
  void testDiffContainsLineInterval(
      Map<String, List<Integer>> lines,
      String path,
      int intervalStart,
      int intervalEnd,
      boolean result
  ) {
    // when
    LineDiff diff = new LineDiff(linesByPath(lines));
    // then
    assertEquals(result, diff.contains(path, intervalStart, intervalEnd));
  }

  @TableTest({
    "scenario                        | lines                                    ",
    "empty diff                      | [:]                                      ",
    "single path with single line    | [path: [10]]                             ",
    "single path with multiple lines | [path: [10, 11, 13]]                     ",
    "multiple paths with empty lines | [path: [10, 11, 12, 13], path-b: []]     ",
    "multiple paths with lines       | [path: [10, 11, 12, 13], path-b: [8, 18]]"
  })
  void testSerialization(Map<String, List<Integer>> lines) {
    // given
    LineDiff diff = new LineDiff(linesByPath(lines));
    // when
    Serializer serializer = new Serializer();
    diff.serialize(serializer);
    ByteBuffer buffer = serializer.flush();
    // then
    assertEquals(diff, LineDiff.deserialize(buffer));
  }
}
