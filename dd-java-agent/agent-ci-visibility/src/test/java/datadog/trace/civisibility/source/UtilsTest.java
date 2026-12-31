package datadog.trace.civisibility.source;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.tabletest.junit.TableTest;

class UtilsTest {
  private static final byte[] CAFEBABE = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE};

  @TableTest({
    "scenario       | clazz                                                     ",
    "UtilsTestClass | datadog.trace.civisibility.source.UtilsTest$UtilsTestClass",
    "Object         | java.lang.Object                                          "
  })
  void testGetsClassStream(Class<?> clazz) throws IOException {
    try (InputStream stream = Utils.getClassStream(clazz)) {
      assertNotNull(stream);
      assertArrayEquals(CAFEBABE, readMagicNumber(stream));
    }
  }

  private static byte[] readMagicNumber(InputStream stream) throws IOException {
    byte[] bytes = new byte[4];
    new DataInputStream(stream).readFully(bytes);
    return bytes;
  }

  private static final class UtilsTestClass {
  }
}
