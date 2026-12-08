package datadog.trace.civisibility.git;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.git.GitInfo;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LocalFSGitInfoLineEndingsTest {
  @TempDir Path gitDirectory;

  @ParameterizedTest
  @ValueSource(strings = {"", "\n", "\r\n"})
  void resolvesHeadAndLooseRef(String lineEnding) throws Exception {
    String sha = "0797c248e019314fc1d91a483e859b32f4509953";
    String objectPath = "objects/07/97c248e019314fc1d91a483e859b32f4509953";
    Path object = gitDirectory.resolve(objectPath);
    Files.createDirectories(object.getParent());
    try (InputStream fixture =
        getClass().getResourceAsStream("/ci/git/with_commits/git/" + objectPath)) {
      Files.copy(fixture, object);
    }

    Path ref = gitDirectory.resolve("refs/heads/main");
    Files.createDirectories(ref.getParent());
    Files.write(ref, (sha + lineEnding).getBytes(UTF_8));
    Files.write(
        gitDirectory.resolve("HEAD"), ("ref: refs/heads/main" + lineEnding).getBytes(UTF_8));

    GitInfo info = new LocalFSGitInfoExtractor().headCommit(gitDirectory.toString());
    assertEquals("main", info.getBranch());
    assertEquals(sha, info.getCommit().getSha());
  }
}
