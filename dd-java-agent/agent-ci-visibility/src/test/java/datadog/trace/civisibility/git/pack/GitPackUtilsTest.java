package datadog.trace.civisibility.git.pack;

import static datadog.trace.civisibility.git.pack.GitPackTestHelper.file;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URISyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.converter.ArgumentConversionException;
import org.junit.jupiter.params.converter.ConvertWith;
import org.junit.jupiter.params.converter.TypedArgumentConverter;
import org.tabletest.junit.TableTest;

class GitPackUtilsTest {

  @TableTest({
    "scenario | idxPath                          | expectedVersion",
    "v1       | ci/git/pack/utils/version/v1.idx | 1              ",
    "v2       | ci/git/pack/utils/version/v2.idx | 2              "
  })
  void testExtractCorrectGitPackVersion(String idxPath, short expectedVersion)
      throws URISyntaxException, IOException {
    // when
    short version = GitPackUtils.extractGitPackVersion(file(idxPath));

    // then
    assertEquals(expectedVersion, version);
  }

  @TableTest({
    "scenario | idxPath                          | expectedPackFilename",
    "v2       | ci/git/pack/utils/version/v2.idx | v2.pack             "
  })
  void testReturnCorrectPackFilenameBasedOnIdxFile(String idxPath, String expectedPackFilename)
      throws URISyntaxException {
    // when
    File packFile = GitPackUtils.getPackFile(file(idxPath));

    // then
    assertEquals(expectedPackFilename, packFile.getName());
  }

  @TableTest({
    "scenario  | filePath                         | expectedBytes",
    "v2 header | ci/git/pack/utils/version/v2.idx | HEADER       "
  })
  void testReadBytesCorrectly(
      String filePath, @ConvertWith(ExpectedBytesConverter.class) byte[] expectedBytes)
      throws URISyntaxException, IOException {
    // setup
    try (RandomAccessFile randomAccessFile = new RandomAccessFile(file(filePath), "r")) {
      // when
      byte[] bytes = GitPackUtils.readBytes(randomAccessFile, 4);

      // then
      assertArrayEquals(expectedBytes, bytes);
    }
  }

  @Test
  void testConvertHexToByteArrayCorrectly() {
    // setup
    byte[] expectedBytes = new byte[] {1, 35, 69, 103, -119, -85, -51, -17};

    // when
    byte[] bytes = GitPackUtils.hexToByteArray("0123456789abcdef");

    // then
    assertArrayEquals(expectedBytes, bytes);
  }

  /** Resolves expected bytes from a {@link GitPackUtils} constant. */
  static class ExpectedBytesConverter extends TypedArgumentConverter<String, byte[]> {
    ExpectedBytesConverter() {
      super(String.class, byte[].class);
    }

    @Override
    protected byte[] convert(String source) {
      if ("HEADER".equals(source)) {
        return GitPackUtils.HEADER;
      }
      throw new ArgumentConversionException("Unknown expected bytes: " + source);
    }
  }
}
