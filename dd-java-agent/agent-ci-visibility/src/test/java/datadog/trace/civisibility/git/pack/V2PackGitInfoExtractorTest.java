package datadog.trace.civisibility.git.pack;

import static datadog.trace.civisibility.git.GitObject.COMMIT_TYPE;
import static datadog.trace.civisibility.git.pack.GitPackObject.ERROR_PACK_OBJECT;
import static datadog.trace.civisibility.git.pack.GitPackObject.NOT_FOUND_PACK_OBJECT;
import static datadog.trace.civisibility.git.pack.GitPackTestHelper.file;
import static datadog.trace.civisibility.git.pack.GitPackTestHelper.inflate;
import static datadog.trace.civisibility.git.pack.VersionedPackGitInfoExtractor.SIZE_INDEX;
import static datadog.trace.civisibility.git.pack.VersionedPackGitInfoExtractor.TYPE_INDEX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URISyntaxException;
import java.util.zip.DataFormatException;
import org.junit.jupiter.params.converter.ArgumentConversionException;
import org.junit.jupiter.params.converter.ConvertWith;
import org.junit.jupiter.params.converter.TypedArgumentConverter;
import org.tabletest.junit.TableTest;

class V2PackGitInfoExtractorTest {
  private final V2PackGitInfoExtractor sut = new V2PackGitInfoExtractor();

  @TableTest({
      "scenario          | idxPath                                        | packPath     "
      + "                                   | commitSha                                | "
      + "expectedType          | expectedContent                                 ",
      "invalid pack size | ci/git/pack/extractor/v2/invalid-pack-size.idx | "
      + "ci/git/pack/extractor/v2/invalid-pack-size.pack | "
      + "0000000000000000000000000000000000000000 | ERROR_PACK_OBJECT     | ERROR_PACK_"
      + "OBJECT                               ",
      "commit not found  | ci/git/pack/extractor/v2/pack-v2.idx           | "
      + "ci/git/pack/extractor/v2/pack-v2.pack           | "
      + "0000000000000000000000000000000000000000 | NOT_FOUND_PACK_OBJECT | NOT_FOUND_PACK_"
      + "OBJECT                           ",
      "commit found      | ci/git/pack/extractor/v2/pack-v2.idx           | "
      + "ci/git/pack/extractor/v2/pack-v2.pack           | "
      + "5b6f3a6dab5972d73a56dff737bd08d995255c08 | COMMIT_TYPE           | content_"
      + "5b6f3a6dab5972d73a56dff737bd08d995255c08"
  })
  void testExtractGitInfoFromPackfilesV2(
      String idxPath,
      String packPath,
      String commitSha,
      @ConvertWith(ExpectedTypeConverter.class) byte expectedType,
      @ConvertWith(ExpectedContentConverter.class) String expectedContent
  ) throws URISyntaxException, IOException, DataFormatException {
    // when
    GitPackObject gitPackObject = sut.extract(file(idxPath), file(packPath), commitSha);
    // then
    assertEquals(expectedType, gitPackObject.getType());
    assertEquals(expectedContent, inflate(gitPackObject.getDeflatedContent()));
  }

  @TableTest({
      "scenario       | idxPath                              | commitSha                 "
      + "               | totalObjects | previousObjects | indexObjects | expectedShaIndex",
      "sha in pack v2 | ci/git/pack/extractor/v2/pack-v2.idx | "
      + "5b6f3a6dab5972d73a56dff737bd08d995255c08 | 28841        | 10310           | 126   "
      + "       | 10367           "
  })
  void testSearchCorrectShaIndex(
      String idxPath,
      String commitSha,
      int totalObjects,
      int previousObjects,
      int indexObjects,
      int expectedShaIndex
  ) throws URISyntaxException, IOException {
    // setup
    try (RandomAccessFile idx = new RandomAccessFile(file(idxPath), "r")) {
      idx.seek(8L + (256 * 4));
      // when
      int shaIndex = sut.searchSha(idx, commitSha, totalObjects, previousObjects, indexObjects);
      // then
      assertEquals(expectedShaIndex, shaIndex);
    }
  }

  @TableTest({
      "scenario     | idxPath                                                     | "
      + "shaIndex | totalObjects | expectedOffset",
      "small offset | ci/git/pack/utils/offset/offset65535_pos4_total10.idx       | 4    "
      + "    | 10           | 65535         ",
      "large offset | ci/git/pack/utils/offset/offset65535_pos4_total10_large.idx | 4    "
      + "    | 10           | 65535         "
  })
  void testSearchCorrectOffsetFromIdxFile(
      String idxPath,
      int shaIndex,
      int totalObjects,
      long expectedOffset
  ) throws URISyntaxException, IOException {
    // setup
    try (RandomAccessFile idx = new RandomAccessFile(file(idxPath), "r")) {
      // when
      long offset = sut.searchOffset(idx, shaIndex, totalObjects);
      // then
      assertEquals(expectedOffset, offset);
    }
  }

  @TableTest({
    "scenario | packPath                            | expectedSize       ",
    "size 1   | ci/git/pack/utils/size/size1.pack   | 1                  ",
    "size 256 | ci/git/pack/utils/size/size256.pack | 256                ",
    "size 860 | ci/git/pack/utils/size/size860.pack | 860                ",
    "// invalid | ci/git/pack/utils/size/sizeInvalid.pack | -1           "
  })
  void testExtractCorrectGitObjectSizeFromPackFile(String packPath, int expectedSize)
      throws URISyntaxException,
      IOException {
    // setup
    try (RandomAccessFile pack = new RandomAccessFile(file(packPath), "r")) {
      // when
      int[] data = sut.extractGitObjectTypeAndSize(pack);
      // then
      assertEquals(COMMIT_TYPE, data[TYPE_INDEX]);
      assertEquals(expectedSize, data[SIZE_INDEX]);
    }
  }

  /**
   * Resolves an expected git object type from a {@link GitPackObject} or git object constant.
   */
  static class ExpectedTypeConverter extends TypedArgumentConverter<String, Byte> {
    ExpectedTypeConverter() {
      super(String.class, Byte.class);
    }

    @Override
    protected Byte convert(String source) {
      switch (source) {
        case "ERROR_PACK_OBJECT":
          return ERROR_PACK_OBJECT.getType();
        case "NOT_FOUND_PACK_OBJECT":
          return NOT_FOUND_PACK_OBJECT.getType();
        case "COMMIT_TYPE":
          return COMMIT_TYPE;
        default:
          throw new ArgumentConversionException("Unknown expected type: " + source);
      }
    }
  }

  /**
   * Resolves the expected inflated content from a {@link GitPackObject} constant or helper.
   */
  static class ExpectedContentConverter extends TypedArgumentConverter<String, String> {
    ExpectedContentConverter() {
      super(String.class, String.class);
    }

    @Override
    protected String convert(String source) {
      try {
        switch (source) {
          case "ERROR_PACK_OBJECT":
            return inflate(ERROR_PACK_OBJECT.getDeflatedContent());
          case "NOT_FOUND_PACK_OBJECT":
            return inflate(NOT_FOUND_PACK_OBJECT.getDeflatedContent());
          case "content_5b6f3a6dab5972d73a56dff737bd08d995255c08":
            return GitPackTestHelper.content_5b6f3a6dab5972d73a56dff737bd08d995255c08();
          default:
            throw new ArgumentConversionException("Unknown expected content: " + source);
        }
      } catch (IOException | DataFormatException e) {
        throw new ArgumentConversionException("Cannot load expected content: " + source, e);
      }
    }
  }
}
