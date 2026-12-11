package datadog.trace.civisibility.source.index;

import static datadog.trace.civisibility.source.index.SourcePathAssertions.assertSinglePath;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityConfig;
import datadog.trace.api.civisibility.CiVisibilityCoverageConfig;
import datadog.trace.api.civisibility.domain.Language;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import org.junit.jupiter.api.Test;

class RepoIndexSourcePathResolverTest {

  /** KotlinClass is a public class declared in KotlinFixtures.kt. */
  private static final String KOTLIN_FIXTURES_NAME =
      KotlinClass.class.getPackage().getName() + ".KotlinFixtures";

  private final Config config = ciVisibilityConfig();
  private final PackageResolver packageResolver = mock(PackageResolver.class);
  private final ResourceResolver resourceResolver = mock(ResourceResolver.class);
  private final FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix());
  private final String repoRoot = getRepoRoot();

  @Test
  void testSourcePathResolution() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths =
        sourcePathResolver.getSourcePaths(RepoIndexSourcePathResolverTest.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForInnerClass() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths = sourcePathResolver.getSourcePaths(InnerClass.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForNestedInnerClass() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths =
        sourcePathResolver.getSourcePaths(InnerClass.NestedInnerClass.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForAnonymousClass() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Runnable anonymousRunnable =
        new Runnable() {
          @Override
          public void run() {}
        };
    Collection<String> sourcePaths =
        sourcePathResolver.getSourcePaths(anonymousRunnable.getClass());

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForPackagePrivateClass() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths = sourcePathResolver.getSourcePaths(PackagePrivateClass.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForClassNestedIntoPackagePrivateClass() throws IOException {
    String expectedSourcePath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths =
        sourcePathResolver.getSourcePaths(PackagePrivateClass.NestedIntoPackagePrivateClass.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathResolutionForNonJavaClassWhoseFileNameIsDifferentFromClassName()
      throws IOException {
    String expectedSourcePath =
        givenSourceFile(KOTLIN_FIXTURES_NAME, repoRoot + "/src", Language.KOTLIN);

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePaths = sourcePathResolver.getSourcePaths(KotlinClass.class);

    // then
    assertSinglePath(expectedSourcePath, sourcePaths);
  }

  @Test
  void testSourcePathForNonIndexedClass() {
    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();

    // then
    assertTrue(sourcePathResolver.getSourcePaths(RepoIndexSourcePathResolver.class).isEmpty());
  }

  @Test
  void testSourcePathForNonIndexedPackagePrivateClass() {
    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();

    // then
    assertTrue(sourcePathResolver.getSourcePaths(PackagePrivateClass.class).isEmpty());
  }

  @Test
  void testFileIndexingFailure() throws IOException {
    Path classPath =
        fileSystem.getPath(
            generateSourceFileName(
                RepoIndexSourcePathResolverTest.class.getName(), repoRoot, Language.JAVA));
    when(packageResolver.getPackage(classPath)).thenThrow(new IOException());

    Files.createDirectories(classPath.getParent());
    Files.write(classPath, "STUB CLASS BODY".getBytes());

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();

    // then
    assertTrue(sourcePathResolver.getSourcePaths(RepoIndexSourcePathResolverTest.class).isEmpty());
  }

  @Test
  void testSourcePathResolutionForRepoWithMultipleFiles() throws IOException {
    String expectedSourcePathOne =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src");
    String expectedSourcePathTwo =
        givenSourceFile(KOTLIN_FIXTURES_NAME, repoRoot + "/src", Language.KOTLIN);

    givenRepoFile(fileSystem.getPath(repoRoot, "README.md"));

    // when
    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();
    Collection<String> sourcePathsOne =
        sourcePathResolver.getSourcePaths(RepoIndexSourcePathResolverTest.class);
    Collection<String> sourcePathsTwo = sourcePathResolver.getSourcePaths(InnerClass.class);
    Collection<String> sourcePathsThree = sourcePathResolver.getSourcePaths(KotlinClass.class);

    // then
    assertSinglePath(expectedSourcePathOne, sourcePathsOne);
    assertSinglePath(expectedSourcePathOne, sourcePathsTwo);
    assertSinglePath(expectedSourcePathTwo, sourcePathsThree);
  }

  @Test
  void testTryingToResolveADuplicateKeyReturnsBothCandidates() throws IOException {
    String expectedJavaPath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src/java");
    String expectedScalaPath =
        givenSourceFile(RepoIndexSourcePathResolverTest.class, repoRoot + "/src/scala");

    RepoIndexSourcePathResolver sourcePathResolver = newSourcePathResolver();

    // when
    Collection<String> sourcePaths =
        sourcePathResolver.getSourcePaths(RepoIndexSourcePathResolverTest.class);

    // then
    assertEquals(2, sourcePaths.size());
    assertTrue(sourcePaths.containsAll(asList(expectedJavaPath, expectedScalaPath)));
  }

  private RepoIndexSourcePathResolver newSourcePathResolver() {
    return new RepoIndexSourcePathResolver(
        new RepoIndexBuilder(config, repoRoot, packageResolver, resourceResolver, fileSystem));
  }

  private String givenSourceFile(Class<?> clazz, String sourceRoot) throws IOException {
    return givenSourceFile(clazz.getName(), sourceRoot, Language.JAVA);
  }

  private String givenSourceFile(String qualifiedName, String sourceRoot, Language language)
      throws IOException {
    Path classPath =
        fileSystem.getPath(generateSourceFileName(qualifiedName, sourceRoot, language));
    Path packagePath = fileSystem.getPath(sourceRoot).relativize(classPath).getParent();
    when(packageResolver.getPackage(classPath)).thenReturn(packagePath);

    givenRepoFile(classPath);

    return fileSystem.getPath(repoRoot).relativize(classPath).toString();
  }

  private static void givenRepoFile(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.write(file, "STUB FILE BODY".getBytes());
  }

  private static String generateSourceFileName(
      String qualifiedName, String sourceRoot, Language language) {
    return sourceRoot
        + File.separator
        + qualifiedName.replace(".", File.separator)
        + language.getExtension();
  }

  private static String getRepoRoot() {
    String testClassLocation =
        RepoIndexSourcePathResolverTest.class
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .getFile();
    String mainClassLocation =
        RepoIndexSourcePathResolver.class
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .getFile();

    int minLength = Math.min(testClassLocation.length(), mainClassLocation.length());
    for (int i = 0; i < minLength; i++) {
      if (testClassLocation.charAt(i) != mainClassLocation.charAt(i)) {
        return testClassLocation.substring(0, i);
      }
    }
    return testClassLocation.substring(0, minLength);
  }

  private static Config ciVisibilityConfig() {
    Config config = mock(Config.class);
    when(config.getCiVisibilityConfig()).thenReturn(mock(CiVisibilityConfig.class));
    when(config.getCiVisibilityCoverageConfig()).thenReturn(mock(CiVisibilityCoverageConfig.class));
    return config;
  }

  private static final class InnerClass {
    private static final class NestedInnerClass {}
  }
}

class PackagePrivateClass {
  class NestedIntoPackagePrivateClass {}
}
