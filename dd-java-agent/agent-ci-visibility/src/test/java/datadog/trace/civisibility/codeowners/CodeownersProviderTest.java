package datadog.trace.civisibility.codeowners;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodeownersProviderTest {

  private static final String REPO_ROOT = "/repo/root";

  @ParameterizedTest(name = "test codeowners loading: {0}")
  @ValueSource(
      strings = {
        REPO_ROOT + "/CODEOWNERS",
        REPO_ROOT + "/.github/CODEOWNERS",
        REPO_ROOT + "/.gitlab/CODEOWNERS",
        REPO_ROOT + "/docs/CODEOWNERS"
      })
  void testCodeownersLoading(String path) throws IOException {
    // setup
    try (FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix())) {
      Path codeownersPath = fileSystem.getPath(path);

      try (InputStream sample =
          CodeownersProviderTest.class
              .getClassLoader()
              .getResourceAsStream("ci/codeowners/CODEOWNERS_sample")) {
        Files.createDirectories(codeownersPath.getParent());
        Files.copy(sample, codeownersPath);
      }

      // when
      CodeownersProvider codeownersProvider = new CodeownersProvider(fileSystem);
      Codeowners codeowners = codeownersProvider.build(REPO_ROOT);
      Collection<String> owners = codeowners.getOwners("folder/MyClass.java");

      // then
      assertEquals(asList("@global-owner1", "@global-owner2"), owners);
    }
  }
}
