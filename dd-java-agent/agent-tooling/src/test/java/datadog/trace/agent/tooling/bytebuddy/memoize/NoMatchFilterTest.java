package datadog.trace.agent.tooling.bytebuddy.memoize;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.utils.ClassNameFilter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NoMatchFilterTest {

  @TempDir Path cacheDir;

  @Test
  void persistedFilterCanBeSeeded() throws IOException {
    Path noMatchFile = cacheDir.resolve("test-nomatch.filter");
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.Uninteresting");

    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile);
    assertTrue(seeded.contains("com.example.Uninteresting"));
    assertFalse(seeded.contains("com.example.Interesting"));
    assertNoTempFilesLeft();
  }

  @Test
  void laterPersistReplacesEarlierSnapshot() throws IOException {
    Path noMatchFile = cacheDir.resolve("test-nomatch.filter");
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.First");
    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    filter.add("com.example.Second");
    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile);
    assertTrue(seeded.contains("com.example.First"));
    assertTrue(seeded.contains("com.example.Second"));
    assertNoTempFilesLeft();
  }

  @Test
  void failedPersistKeepsExistingFile() throws IOException {
    Path missingDir = cacheDir.resolve("missing");
    Path noMatchFile = missingDir.resolve("test-nomatch.filter");

    // no directory to write the temporary file into; must not throw
    NoMatchFilter.persistNoMatchFilter(noMatchFile, new ClassNameFilter(256));

    assertFalse(Files.exists(noMatchFile));
    try (Stream<Path> files = Files.list(cacheDir)) {
      assertArrayEquals(new Path[0], files.toArray(Path[]::new));
    }
  }

  private void assertNoTempFilesLeft() throws IOException {
    try (Stream<Path> files = Files.list(cacheDir)) {
      assertArrayEquals(
          new Path[] {cacheDir.resolve("test-nomatch.filter")}, files.toArray(Path[]::new));
    }
  }
}
