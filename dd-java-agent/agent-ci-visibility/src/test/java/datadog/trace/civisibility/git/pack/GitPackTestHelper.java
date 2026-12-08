package datadog.trace.civisibility.git.pack;

import static datadog.trace.civisibility.TestUtils.readResource;
import static datadog.trace.civisibility.TestUtils.resourcePath;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

public class GitPackTestHelper {

  public static String content_5b6f3a6dab5972d73a56dff737bd08d995255c08() throws IOException {
    return readResource("ci/git/pack/content_5b6f3a6dab5972d73a56dff737bd08d995255c08.txt");
  }

  public static String inflate(byte[] deflated) throws IOException, DataFormatException {
    if (deflated == null) {
      return null;
    }

    try (ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
      Inflater inflater = new Inflater();
      inflater.setInput(deflated);

      byte[] buffer = new byte[4 * 1024];
      while (!inflater.finished()) {
        int size = inflater.inflate(buffer);
        outputStream.write(buffer, 0, size);
      }

      byte[] decompressed = outputStream.toByteArray();
      return new String(decompressed);
    }
  }

  public static File file(String filepath) throws URISyntaxException {
    return resourcePath(filepath).toFile();
  }
}
