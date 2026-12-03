package datadog.trace.civisibility.diff;

import static datadog.trace.civisibility.LinesTestHelper.linesByPath;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import org.tabletest.junit.TableTest;

class DiffTest {

  @TableTest({
    "scenario                        | lines                                    ",
    "empty diff                      | [:]                                      ",
    "single path with single line    | [path: [10]]                             ",
    "single path with multiple lines | [path: [10, 11, 13]]                     ",
    "multiple paths with empty lines | [path: [10, 11, 12, 13], path-b: []]     ",
    "multiple paths with lines       | [path: [10, 11, 12, 13], path-b: [8, 18]]"
  })
  void testDiffsSerialization(Map<String, List<Integer>> lines) {
    Diff diff = new LineDiff(linesByPath(lines));

    // when
    Serializer serializer = new Serializer();
    Diff.SERIALIZER.serialize(diff, serializer);
    ByteBuffer buffer = serializer.flush();
    Diff diffCopy = Diff.SERIALIZER.deserialize(buffer);

    // then
    assertEquals(diff, diffCopy);
  }
}
