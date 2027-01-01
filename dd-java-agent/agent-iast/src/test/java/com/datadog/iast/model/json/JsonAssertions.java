package com.datadog.iast.model.json;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.json.JSONException;
import org.skyscreamer.jsonassert.JSONAssert;

/**
 * JSON assertions against documents stored as test resources.
 */
public final class JsonAssertions {
  private JsonAssertions() {
  }

  /**
   * Strictly compares {@code actual} with the JSON document stored in the resource {@code name},
   * resolved relative to this package.
   */
  static void assertJsonResource(String name, String actual) throws IOException, JSONException {
    assertJsonResource(JsonAssertions.class, name, actual);
  }

  /**
   * Strictly compares {@code actual} with the JSON document stored in the resource {@code name},
   * resolved relative to the package of {@code anchor}.
   */
  public static void assertJsonResource(Class<?> anchor, String name, String actual)
      throws IOException,
      JSONException {
    JSONAssert.assertEquals(readResource(anchor, name), actual, true);
  }

  private static String readResource(Class<?> anchor, String name) throws IOException {
    try (InputStream stream = anchor.getResourceAsStream(name)) {
      assertNotNull(stream, "missing resource " + name);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      int read;
      while ((read = stream.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return new String(out.toByteArray(), UTF_8);
    }
  }
}
