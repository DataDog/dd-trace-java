package datadog.trace.civisibility.git.pack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class GitPackObjectTest {

  @Test
  void testGitpackObject() {
    // setup
    int testShaIndex = 1;
    byte testType = (byte) 0;
    byte[] testContent = new byte[0];
    boolean testErrorFlag = true;

    // when
    GitPackObject obj = new GitPackObject(testShaIndex, testType, testContent, testErrorFlag);

    // then
    assertEquals(testShaIndex, obj.getShaIndex());
    assertArrayEquals(testContent, obj.getDeflatedContent());
    assertEquals(testErrorFlag, obj.raisedError());
  }
}
