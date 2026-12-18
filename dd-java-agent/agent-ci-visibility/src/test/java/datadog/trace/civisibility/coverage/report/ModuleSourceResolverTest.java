package datadog.trace.civisibility.coverage.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.civisibility.source.index.PackageResolverImpl;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModuleSourceResolverTest {

  @TempDir Path repoRoot;

  @Test
  void resolvesFileInItsPackageFolder() throws IOException {
    write("module-a/src/main/java/com/example/Shared.java", "package com.example;");
    write("module-b/src/main/java/com/example/Shared.java", "package com.example;");

    assertEquals(
        "module-b/src/main/java/com/example/Shared.java",
        resolver("module-b/src/main/java").resolve("com/example", "Shared.java"));
  }

  @Test
  void resolvesFileInTheDefaultPackage() throws IOException {
    write("module-a/src/main/java/Main.java", "public class Main {}");

    assertEquals(
        "module-a/src/main/java/Main.java",
        resolver("module-a/src/main/java").resolve("", "Main.java"));
  }

  @Test
  void resolvesKotlinFileOutsideItsPackageFolder() throws IOException {
    write("module-a/src/main/kotlin/Util.kt", "package com.example.util\n\nfun util() = 1\n");
    write(
        "module-a/src/main/kotlin/other/Util.kt", "package com.example.other\n\nfun util() = 2\n");

    ModuleSourceResolver resolver = resolver("module-a/src/main/java", "module-a/src/main/kotlin");
    assertEquals(
        "module-a/src/main/kotlin/Util.kt", resolver.resolve("com/example/util", "Util.kt"));
    assertEquals(
        "module-a/src/main/kotlin/other/Util.kt", resolver.resolve("com/example/other", "Util.kt"));
  }

  @Test
  void doesNotResolveAmbiguousFile() throws IOException {
    write("module-a/src/main/kotlin/one/Util.kt", "package com.example\n");
    write("module-a/src/main/kotlin/two/Util.kt", "package com.example\n");

    assertNull(resolver("module-a/src/main/kotlin").resolve("com/example", "Util.kt"));
  }

  @Test
  void doesNotResolveAmbiguousFileAcrossMultipleSourceRoots() throws IOException {
    write("module-a/src/main/java/com/example/Support.java", "package com.example;");
    write("module-a/src/extra/java/com/example/Support.java", "package com.example;");

    assertNull(
        resolver("module-a/src/main/java", "module-a/src/extra/java")
            .resolve("com/example", "Support.java"));
  }

  @Test
  void resolvesFileWhenDuplicateOrEquivalentSourceRootsPointToSameFile() throws IOException {
    write("module-a/src/main/java/com/example/Support.java", "package com.example;");
    write("module-a/src/main/kotlin/Util.kt", "package com.example.util\n");

    ModuleSourceResolver resolver =
        resolver(
            "module-a/src/main/java",
            "module-a/src/main/java",
            "module-a/src/main/../main/java",
            "module-a/src/main/kotlin",
            "module-a/src/main/../main/kotlin");
    assertEquals(
        "module-a/src/main/java/com/example/Support.java",
        resolver.resolve("com/example", "Support.java"));
    assertEquals(
        "module-a/src/main/kotlin/Util.kt", resolver.resolve("com/example/util", "Util.kt"));
  }

  @Test
  void doesNotResolveFilesOfOtherModules() throws IOException {
    // e.g. a generated source, whose name matches a file in another module
    write("module-a/src/main/java/com/example/Generated.java", "package com.example;");
    write("module-b/src/main/java/com/example/Other.java", "package com.example;");

    assertNull(resolver("module-b/src/main/java").resolve("com/example", "Generated.java"));
  }

  @Test
  void doesNotResolveFilesOutsideTheRepository() throws IOException {
    Path outside = Files.createTempDirectory("outside-repo");
    Path file = outside.resolve("com/example/Outside.java");
    Files.createDirectories(file.getParent());
    Files.write(file, "package com.example;".getBytes(StandardCharsets.UTF_8));

    ModuleSourceResolver resolver =
        new ModuleSourceResolver(
            Collections.singletonList(outside.toFile()),
            repoRoot.toString(),
            new PackageResolverImpl(FileSystems.getDefault()));
    assertNull(resolver.resolve("com/example", "Outside.java"));
  }

  @Test
  void resolvesNothingWithoutARepositoryRoot() throws IOException {
    write("module-a/src/main/java/com/example/Shared.java", "package com.example;");

    ModuleSourceResolver resolver =
        new ModuleSourceResolver(
            Collections.singletonList(repoRoot.resolve("module-a/src/main/java").toFile()),
            null,
            new PackageResolverImpl(FileSystems.getDefault()));
    assertNull(resolver.resolve("com/example", "Shared.java"));
  }

  private ModuleSourceResolver resolver(String... sourceRoots) {
    File[] roots = new File[sourceRoots.length];
    for (int i = 0; i < sourceRoots.length; i++) {
      roots[i] = repoRoot.resolve(sourceRoots[i]).toFile();
    }
    return new ModuleSourceResolver(
        Arrays.asList(roots),
        repoRoot.toString(),
        new PackageResolverImpl(FileSystems.getDefault()));
  }

  private void write(String relativePath, String content) throws IOException {
    Path file = repoRoot.resolve(relativePath);
    Files.createDirectories(file.getParent());
    Files.write(file, content.getBytes(StandardCharsets.UTF_8));
  }
}
