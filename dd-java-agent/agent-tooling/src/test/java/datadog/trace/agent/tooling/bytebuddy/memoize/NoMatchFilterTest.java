package datadog.trace.agent.tooling.bytebuddy.memoize;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import datadog.instrument.utils.ClassNameFilter;
import java.io.File;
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

    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), filter, true);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile.toFile());
    assertTrue(seeded.contains("com.example.Uninteresting"));
    assertFalse(seeded.contains("com.example.Interesting"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void laterPersistReplacesEarlierSnapshot() throws IOException {
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter filter = new ClassNameFilter(256);
    filter.add("com.example.First");
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), filter, true);

    filter.add("com.example.Second");
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), filter, true);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile.toFile());
    assertTrue(seeded.contains("com.example.First"));
    assertTrue(seeded.contains("com.example.Second"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void installSnapshotKeepsExistingFilter() throws IOException {
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter published = new ClassNameFilter(256);
    published.add("com.example.Published");
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), published, true);

    // e.g. another JVM sharing the cache directory already saved its complete filter
    ClassNameFilter snapshot = new ClassNameFilter(256);
    snapshot.add("com.example.Snapshot");
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), snapshot, false);

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile.toFile());
    assertTrue(seeded.contains("com.example.Published"));
    assertFalse(seeded.contains("com.example.Snapshot"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void installSnapshotIsWrittenWhenNoFilterExists() throws IOException {
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    ClassNameFilter snapshot = new ClassNameFilter(256);
    snapshot.add("com.example.Snapshot");

    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), snapshot, false);

    assertTrue(
        NoMatchFilter.seedNoMatchFilter(noMatchFile.toFile()).contains("com.example.Snapshot"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void failedPersistDoesNotThrowOrLeaveFiles() throws IOException {
    Path noMatchFile = cacheDir.resolve("missing").resolve(FILTER_NAME);

    // no directory to write the temporary file into; must not throw
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), new ClassNameFilter(256), true);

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
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), filter, true);

    Set<PosixFilePermission> original = Files.getPosixFilePermissions(cacheDir);
    Files.setPosixFilePermissions(cacheDir, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assumeFalse(Files.isWritable(cacheDir), "directory still writable, e.g. running as root");
      filter.add("com.example.Second");
      NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), filter, true);
    } finally {
      Files.setPosixFilePermissions(cacheDir, original);
    }

    ClassNameFilter seeded = NoMatchFilter.seedNoMatchFilter(noMatchFile.toFile());
    assertTrue(seeded.contains("com.example.First"));
    assertFalse(seeded.contains("com.example.Second"));
    assertOnlyFilterFileLeft(noMatchFile);
  }

  @Test
  void persistedFileFollowsUmask() throws IOException {
    assumeTrue(isPosix());
    Path noMatchFile = cacheDir.resolve(FILTER_NAME);
    NoMatchFilter.persistNoMatchFilter(noMatchFile.toFile(), new ClassNameFilter(256), true);

    // a plainly created file shows what the umask allows; the filter must not be stricter
    Path reference = cacheDir.resolve("reference");
    try (OutputStream ignored = Files.newOutputStream(reference)) {}
    assertEquals(
        Files.getPosixFilePermissions(reference), Files.getPosixFilePermissions(noMatchFile));
  }

  @Test
  void emptyCacheDirMeansWorkingDirectory() {
    File workingDir = new File("").getAbsoluteFile();
    assertEquals(
        new File(workingDir, FILTER_NAME), NoMatchFilter.resolveNoMatchFile("", FILTER_NAME));
  }

  @Test
  void relativeCacheDirIsResolvedAgainstWorkingDirectory() {
    File noMatchFile = NoMatchFilter.resolveNoMatchFile("cache", FILTER_NAME);
    assertTrue(noMatchFile.isAbsolute());
    assertEquals(new File(new File("cache").getAbsoluteFile(), FILTER_NAME), noMatchFile);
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
