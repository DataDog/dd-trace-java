package datadog.trace.civisibility.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.tabletest.junit.TableTest;

class TestIdentifierSerializerTest {
  @TableTest({
      "scenario                               | suitesNamesAndParameters                 "
      + "                                          ",
      // empty
      "empty                                  | []                                       "
      + "                                          ",
      // single test
      "single test                            | [suite, name, '']                        "
      + "                                          ",
      "single test with unicode name          | [suite, '𝕄 add user properties 𝕎 "
      + "addUserProperties()', '']                         ",
      "single test with parameters            | [suite, name, parameters]                "
      + "                                          ",
      "single test with JSON parameters       | [suite, name, '{\"metadata\":{\"test_"
      + "name\":\"test display name with #a #b #c\"}}']",
      // multiple tests
      "multiple tests with parameters         | [suite, name, parameters, a, b, c]       "
      + "                                          ",
      "multiple tests, second with parameters | [suite, name, '', a, b, c]               "
      + "                                          ",
      "multiple tests without parameters      | [suite, name, '', a, b, '']              "
      + "                                          ",
      "multiple tests, first with parameters  | [suite, name, parameters, a, b, '']      "
      + "                                          "
  })
  void testSerialization(List<String> suitesNamesAndParameters) {
    // given
    List<TestIdentifier> tests = toTestIdentifiers(suitesNamesAndParameters);
    // when
    Serializer serializer = new Serializer();
    serializer.write(tests, TestIdentifierSerializer::serialize);
    ByteBuffer serializedTests = serializer.flush();
    List<TestIdentifier> deserializedTests =
        Serializer.readList(serializedTests, TestIdentifierSerializer::deserialize);
    // then
    assertEquals(tests, deserializedTests);
  }

  /**
   * Maps consecutive {@code suite, name, parameters} triplets to {@link TestIdentifier} instances.
   * Blank parameters are normalized to {@code null} by the {@link TestIdentifier} constructor.
   */
  private static List<TestIdentifier> toTestIdentifiers(List<String> suitesNamesAndParameters) {
    assertEquals(
        0,
        suitesNamesAndParameters.size() % 3,
        "expected suite, name and parameters triplets"
    );
    List<TestIdentifier> tests = new ArrayList<>();
    for (int index = 0; index < suitesNamesAndParameters.size(); index += 3) {
      tests.add(
          new TestIdentifier(
              suitesNamesAndParameters.get(index),
              suitesNamesAndParameters.get(index + 1),
              suitesNamesAndParameters.get(index + 2)
          )
      );
    }
    return tests;
  }
}
