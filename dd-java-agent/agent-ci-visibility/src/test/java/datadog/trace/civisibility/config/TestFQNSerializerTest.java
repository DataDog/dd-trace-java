package datadog.trace.civisibility.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.civisibility.config.TestFQN;
import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.tabletest.junit.TableTest;

class TestFQNSerializerTest {

  @TableTest({
    "scenario                      | suitesAndNames                                        ",
    // empty
    "empty                         | []                                                    ",
    // single test
    "single test                   | [suite, name]                                         ",
    "single test with unicode name | [suite, '𝕄 add user properties 𝕎 addUserProperties()']",
    "single test repeated 1        | [suite, name]                                         ",
    "single test repeated 2        | [suite, name]                                         ",
    "single test repeated 3        | [suite, name]                                         ",
    // multiple tests
    "multiple tests                | [suite, name, a, b]                                   ",
    "multiple tests repeated 1     | [suite, name, a, b]                                   ",
    "multiple tests repeated 2     | [suite, name, a, b]                                   ",
    "multiple tests repeated 3     | [suite, name, a, b]                                   "
  })
  void testSerialization(List<String> suitesAndNames) {
    // given
    List<TestFQN> tests = toTestFQNs(suitesAndNames);

    // when
    Serializer serializer = new Serializer();
    serializer.write(tests, TestFQNSerializer::serialize);
    ByteBuffer serializedTests = serializer.flush();
    List<TestFQN> deserializedTests =
        Serializer.readList(serializedTests, TestFQNSerializer::deserialize);

    // then
    assertEquals(tests, deserializedTests);
  }

  /** Maps consecutive {@code suite, name} pairs to {@link TestFQN} instances. */
  private static List<TestFQN> toTestFQNs(List<String> suitesAndNames) {
    assertEquals(0, suitesAndNames.size() % 2, "expected suite and name pairs");
    List<TestFQN> tests = new ArrayList<>();
    for (int index = 0; index < suitesAndNames.size(); index += 2) {
      tests.add(new TestFQN(suitesAndNames.get(index), suitesAndNames.get(index + 1)));
    }
    return tests;
  }
}
