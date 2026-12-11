package datadog.config.processor;

import static java.util.Objects.requireNonNull;

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The inputs of the tests: their resources, the sources of the components, and the jars they
 * compile against.
 */
final class TestInputs {
  /** The system property that the build sets to the source directories of the components. */
  private static final String SOURCES = "datadog.config.processor.sourcePath";

  /** The system property that the build sets to the jars that the component sources use. */
  private static final String CLASSPATH = "datadog.config.processor.classpath";

  private TestInputs() {}

  /**
   * Returns the source path of the components.
   *
   * @return the component source directories, joined by the path separator
   * @throws IllegalStateException if the build did not pass them
   */
  static String sourcePath() {
    return property(SOURCES);
  }

  /**
   * Returns the classpath of the component sources.
   *
   * @return the jars that the component sources compile against, joined by the path separator
   * @throws IllegalStateException if the build did not pass them
   */
  static String classpath() {
    return property(CLASSPATH);
  }

  /**
   * Returns the source file of a component type.
   *
   * @param file the path of the file, relative to a source directory
   * @return the file in the first component source directory that has it
   * @throws IllegalStateException if no component source directory has it
   */
  static Path componentSource(String file) {
    for (String root : sourcePath().split(File.pathSeparator)) {
      Path source = Paths.get(root).resolve(file);
      if (Files.isRegularFile(source)) {
        return source;
      }
    }
    throw new IllegalStateException("No component source directory has " + file);
  }

  /**
   * Returns a test resource.
   *
   * @param name the absolute resource name
   * @return the path of the resource
   */
  static Path resource(String name) {
    try {
      return Paths.get(requireNonNull(TestInputs.class.getResource(name)).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String property(String name) {
    String value = System.getProperty(name);
    if (value == null) {
      throw new IllegalStateException("Set -D" + name + "; the build sets it");
    }
    return value;
  }
}
