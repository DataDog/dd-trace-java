package datadog.trace.instrumentation.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AndroidGradleUtilsTest {

  @TempDir Path projectDir;

  @Test
  void includesAgpAndKotlinExtensionSourceRootsAndExcludesBuildDir() {
    File buildDir = projectDir.resolve("build").toFile();
    File mainJava = projectDir.resolve("src/main/java").toFile();
    File mainKotlin = projectDir.resolve("src/main/kotlin").toFile();
    File generatedMainJava =
        projectDir.resolve("build/generated/source/buildConfig/debug").toFile();
    File generatedMainKotlin = projectDir.resolve("build/generated/ksp/debug/kotlin").toFile();
    File extraKotlin = projectDir.resolve("src/main/extra-kotlin").toFile();
    File debugJava = projectDir.resolve("src/debug/java").toFile();
    File debugKotlin = projectDir.resolve("src/debug/kotlin").toFile();
    File unusedReleaseKotlin = projectDir.resolve("src/release/kotlin").toFile();

    Agp7SourceSet mainSourceSet =
        new Agp7SourceSet(
            "main",
            new DirSet(Arrays.asList(mainJava, generatedMainJava)),
            new DirSet(Arrays.asList(mainKotlin, generatedMainKotlin)));
    Agp6SourceSet debugSourceSet =
        new Agp6SourceSet("debug", new DirSet(Collections.singletonList(debugJava)));
    FakeVariant variant = new FakeVariant(Arrays.asList(mainSourceSet, debugSourceSet));

    Map<String, Object> kotlinSourceSetsByName = new HashMap<>();
    kotlinSourceSetsByName.put(
        "main",
        new KotlinExtensionSourceSet(
            new DirSet(Arrays.asList(mainKotlin, extraKotlin, generatedMainKotlin))));
    kotlinSourceSetsByName.put(
        "debug", new KotlinExtensionSourceSet(new DirSet(Collections.singletonList(debugKotlin))));
    kotlinSourceSetsByName.put(
        "release",
        new KotlinExtensionSourceSet(new DirSet(Collections.singletonList(unusedReleaseKotlin))));

    FakeProject project =
        new FakeProject(
            buildDir,
            new FakeExtensions(
                Collections.singletonMap(
                    "kotlin",
                    new FakeKotlinExtension(new FakeNamedContainer(kotlinSourceSetsByName)))));

    Collection<File> sources = AndroidGradleUtils.getSources(variant, project);

    Set<File> expected =
        new LinkedHashSet<>(
            Arrays.asList(mainJava, mainKotlin, extraKotlin, debugJava, debugKotlin));
    assertEquals(expected, new LinkedHashSet<>(sources));
  }

  @Test
  void handlesJavaOnlyAndroidVariantWithoutKotlinPropertyOrExtension() {
    File buildDir = projectDir.resolve("build").toFile();
    File mainJava = projectDir.resolve("src/main/java").toFile();
    File generatedJava = projectDir.resolve("build/generated/source/r/debug").toFile();

    Agp6SourceSet mainSourceSet =
        new Agp6SourceSet("main", new DirSet(Arrays.asList(mainJava, generatedJava)));
    FakeVariant variant = new FakeVariant(Collections.singletonList(mainSourceSet));
    FakeProject project = new FakeProject(buildDir, new FakeExtensions(Collections.emptyMap()));

    Collection<File> sources = AndroidGradleUtils.getSources(variant, project);

    assertEquals(Collections.singleton(mainJava), new LinkedHashSet<>(sources));
  }

  public static final class FakeVariant {
    private final List<Object> sourceSets;

    FakeVariant(List<Object> sourceSets) {
      this.sourceSets = sourceSets;
    }

    public List<Object> getSourceSets() {
      return sourceSets;
    }
  }

  public static final class Agp7SourceSet {
    private final String name;
    private final DirSet java;
    private final DirSet kotlin;

    Agp7SourceSet(String name, DirSet java, DirSet kotlin) {
      this.name = name;
      this.java = java;
      this.kotlin = kotlin;
    }

    public String getName() {
      return name;
    }

    public DirSet getJava() {
      return java;
    }

    public DirSet getKotlin() {
      return kotlin;
    }
  }

  public static final class Agp6SourceSet {
    private final String name;
    private final DirSet java;

    Agp6SourceSet(String name, DirSet java) {
      this.name = name;
      this.java = java;
    }

    public String getName() {
      return name;
    }

    public DirSet getJava() {
      return java;
    }
  }

  public static final class KotlinExtensionSourceSet {
    private final DirSet kotlin;

    KotlinExtensionSourceSet(DirSet kotlin) {
      this.kotlin = kotlin;
    }

    public DirSet getKotlin() {
      return kotlin;
    }
  }

  public static final class DirSet {
    private final Set<File> srcDirs;

    DirSet(Collection<File> srcDirs) {
      this.srcDirs = new LinkedHashSet<>(srcDirs);
    }

    public Set<File> getSrcDirs() {
      return srcDirs;
    }
  }

  public static final class FakeProject {
    private final File buildDir;
    private final FakeExtensions extensions;

    FakeProject(File buildDir, FakeExtensions extensions) {
      this.buildDir = buildDir;
      this.extensions = extensions;
    }

    public File getBuildDir() {
      return buildDir;
    }

    public FakeExtensions getExtensions() {
      return extensions;
    }
  }

  public static final class FakeExtensions {
    private final Map<String, Object> extensions;

    FakeExtensions(Map<String, Object> extensions) {
      this.extensions = extensions;
    }

    public Object findByName(String name) {
      return extensions.get(name);
    }
  }

  public static final class FakeKotlinExtension {
    private final FakeNamedContainer sourceSets;

    FakeKotlinExtension(FakeNamedContainer sourceSets) {
      this.sourceSets = sourceSets;
    }

    public FakeNamedContainer getSourceSets() {
      return sourceSets;
    }
  }

  public static final class FakeNamedContainer {
    private final Map<String, Object> items;

    FakeNamedContainer(Map<String, Object> items) {
      this.items = items;
    }

    public Object findByName(String name) {
      return items.get(name);
    }
  }
}
