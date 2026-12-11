package datadog.trace.civisibility.source.index;

import static datadog.trace.api.civisibility.domain.Language.GROOVY;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.utils.ClassNameTrie;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RepoIndexTest {

  private static final String MY_CLASS_NAME = RepoIndexTest.class.getName();

  @Test
  void testSerializationAndDeserialization() {
    String myOtherClassName = RepoIndexSourcePathResolverTest.class.getName();

    ClassNameTrie.Builder trieBuilder = new ClassNameTrie.Builder();
    trieBuilder.put(MY_CLASS_NAME, 0);
    trieBuilder.put(myOtherClassName, 1);
    ClassNameTrie trie = trieBuilder.buildTrie();

    List<RepoIndex.SourceRoot> sourceRoots =
        asList(
            new RepoIndex.SourceRoot("myClassSourceRoot", GROOVY),
            new RepoIndex.SourceRoot("myOtherClassSourceRoot", GROOVY));

    RepoIndex repoIndex = new RepoIndex(trie, emptyMap(), sourceRoots, emptyList());

    // when
    ByteBuffer serialized = repoIndex.serialize();
    RepoIndex deserialized = RepoIndex.deserialize(serialized);

    // then
    Collection<String> myClassPaths = deserialized.getSourcePaths(RepoIndexTest.class);
    assertEquals(1, myClassPaths.size());
    assertTrue(myClassPaths.contains(sourcePath("myClassSourceRoot", MY_CLASS_NAME)));
    Collection<String> myOtherClassPaths =
        deserialized.getSourcePaths(RepoIndexSourcePathResolverTest.class);
    assertEquals(1, myOtherClassPaths.size());
    assertTrue(myOtherClassPaths.contains(sourcePath("myOtherClassSourceRoot", myOtherClassName)));
  }

  @Test
  void testSerializationAndDeserializationWithDuplicateKeys() {
    ClassNameTrie.Builder trieBuilder = new ClassNameTrie.Builder();
    trieBuilder.put(MY_CLASS_NAME, 0);
    ClassNameTrie trie = trieBuilder.buildTrie();

    List<RepoIndex.SourceRoot> sourceRoots =
        asList(
            new RepoIndex.SourceRoot("sourceRoot1", GROOVY),
            new RepoIndex.SourceRoot("sourceRoot2", GROOVY));

    List<String> expectedPaths =
        asList(sourcePath("sourceRoot1", MY_CLASS_NAME), sourcePath("sourceRoot2", MY_CLASS_NAME));
    Map<String, List<String>> duplicateKeys = singletonMap(MY_CLASS_NAME, expectedPaths);

    RepoIndex repoIndex = new RepoIndex(trie, duplicateKeys, sourceRoots, emptyList());

    // when
    ByteBuffer serialized = repoIndex.serialize();
    RepoIndex deserialized = RepoIndex.deserialize(serialized);

    // then
    Collection<String> paths = deserialized.getSourcePaths(RepoIndexTest.class);
    assertEquals(2, paths.size());
    assertTrue(paths.containsAll(expectedPaths));
  }

  @Test
  void testGetSourcePathsReturnsAllPathsForDuplicateKey() {
    ClassNameTrie.Builder trieBuilder = new ClassNameTrie.Builder();
    trieBuilder.put(MY_CLASS_NAME, 0);
    ClassNameTrie trie = trieBuilder.buildTrie();

    List<RepoIndex.SourceRoot> sourceRoots =
        asList(
            new RepoIndex.SourceRoot("debug", GROOVY), new RepoIndex.SourceRoot("release", GROOVY));

    String expectedPath1 = sourcePath("debug", MY_CLASS_NAME);
    String expectedPath2 = sourcePath("release", MY_CLASS_NAME);
    Map<String, List<String>> duplicateKeys =
        singletonMap(MY_CLASS_NAME, asList(expectedPath1, expectedPath2));

    RepoIndex repoIndex = new RepoIndex(trie, duplicateKeys, sourceRoots, emptyList());

    // when
    Collection<String> paths = repoIndex.getSourcePaths(RepoIndexTest.class);

    // then
    assertEquals(2, paths.size());
    assertTrue(paths.containsAll(asList(expectedPath1, expectedPath2)));
  }

  @Test
  void testGetSourcePathsReturnsSinglePathForNonDuplicateKey() {
    ClassNameTrie.Builder trieBuilder = new ClassNameTrie.Builder();
    trieBuilder.put(MY_CLASS_NAME, 0);
    ClassNameTrie trie = trieBuilder.buildTrie();

    List<RepoIndex.SourceRoot> sourceRoots =
        singletonList(new RepoIndex.SourceRoot("src/main/groovy", GROOVY));

    RepoIndex repoIndex = new RepoIndex(trie, emptyMap(), sourceRoots, emptyList());

    // when
    Collection<String> paths = repoIndex.getSourcePaths(RepoIndexTest.class);

    // then
    assertEquals(1, paths.size());
    assertEquals(sourcePath("src/main/groovy", MY_CLASS_NAME), paths.iterator().next());
  }

  private static String sourcePath(String sourceRoot, String className) {
    return sourceRoot + "/" + className.replace('.', File.separatorChar) + GROOVY.getExtension();
  }
}
