package datadog.trace.civisibility.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.civisibility.ipc.serialization.Serializer;
import java.nio.ByteBuffer;
import java.util.List;
import org.tabletest.junit.TableTest;

class TestSettingTest {

  @TableTest({
    "scenario                    | tests                        ",
    "// empty                                                   ",
    "empty                       | []                           ",
    "flaky                       | [FLAKY]                      ",
    "known                       | [KNOWN]                      ",
    "quarantined                 | [QUARANTINED]                ",
    "disabled                    | [DISABLED]                   ",
    "attempt to fix              | [ATTEMPT_TO_FIX]             ",
    "attempt to fix, quarantined | [ATTEMPT_TO_FIX, QUARANTINED]"
  })
  void testSerialization(List<TestSetting> tests) {
    // when
    Serializer serializer = new Serializer();
    serializer.write(tests, TestSetting.Serializer::serialize);
    ByteBuffer serializedTests = serializer.flush();
    List<TestSetting> deserializedTests =
        Serializer.readList(serializedTests, TestSetting.Serializer::deserialize);

    // then
    assertEquals(tests, deserializedTests);
  }
}
