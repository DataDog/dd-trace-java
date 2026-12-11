package datadog.trace.agent.tooling.bytebuddy.memoize;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.instrument.utils.ClassNameFilter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NoMatchFilterTest {
  private static final String FILTER_NAME = "test-nomatch.filter";

  @TempDir Path cacheDir;

  @Test
  void persistedFilterCanBeSeeded() throws IOException {
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.Uninteresting");

    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile);
    assertTrue(seeded.contains("com.example.Uninteresting"));
    assertFalse(seeded.contains("com.example.Interesting"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void laterPersistReplacesEarlierSnapshot() throws IOException {
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.First");
    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    filter.add("com.example.Second");
    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile);
    assertTrue(seeded.contains("com.example.First"));
    assertTrue(seeded.contains("com.example.Second"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void failedPersistDoesNotThrowOrLeaveFiles() throws IOException {
    Path noMatchFile = cacheDir.resolve("missing").resolve(FILTER_NAME);

    // no directory to write the temporary file into; must not throw
    NoMatchFilter.persistNoMatchFilter(noMatchFile, new ClassNameFilter(256));

    assertFalse(Files.exists(noMatchFile));
    try (Stream<Path> files = Files.list(cacheDir)) {
      assertArrayEquals(new Path[0], files.toArray(Path[]::new));
    }
  }

  @Test
  void failedPersistKeepsExistingFile() throws IOException {
    assumeTrue(isPosix());
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.First");
    NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);

    Set<PosixFilePermission> original = Files.getPosixFilePermissions(cacheDir);
    Files.setPosixFilePermissions(cacheDir, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assumeFalse(Files.isWritable(cacheDir), "directory still writable, e.g. running as root");
      filter.add("com.example.Second");
      NoMatchFilter.persistNoMatchFilter(noMatchFile, filter);
    } finally {
      Files.setPosixFilePermissions(cacheDir, original);
    }

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile);
    assertTrue(seeded.contains("com.example.First"));
    assertFalse(seeded.contains("com.example.Second"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void persistedFileFollowsUmask() throws IOException {
    assumeTrue(isPosix());
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    NoMatchFilter.persistNoMatchFilter(noMatchFile, new ClassNameFilter(256));

    // a plainly created file shows what the umask allows; the filter must not be stricter
    Path reference = cacheDir.resolve("reference");
    try (OutputStream ignored = Files.newOutputStream(reference)) {}
    assertEquals(
        Files.getPosixFilePermissions(reference), Files.getPosixFilePermissions(noMatchFile));
  }

  private static boolean isPosix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }

  private void assertOnlyFilterFileLeft(Path noMatchFile) throws IOException {
    try (Stream<Path> files = Files.list(cacheDir)) {
      assertArrayEquals(new Path[] {noMatchFile}, files.toArray(Path[]::new));
    }
  }
}
