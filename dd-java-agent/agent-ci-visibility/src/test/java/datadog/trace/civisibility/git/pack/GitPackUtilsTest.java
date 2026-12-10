package datadog.trace.civisibility.git.pack;

import static datadog.trace.civisibility.git.pack.GitPackTestHelper.file;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URISyntaxException;
import org.junit.jupiter.api.Test;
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

  @Test
  void testReadBytesCorrectly() throws URISyntaxException, IOException {
    // setup
    File index = file("ci/git/pack/utils/version/v2.idx");
    try (RandomAccessFile randomAccessFile = new RandomAccessFile(index, "r")) {
      // when
      byte[] bytes = GitPackUtils.readBytes(randomAccessFile, 4);

      // then
      assertArrayEquals(GitPackUtils.HEADER, bytes);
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
}
