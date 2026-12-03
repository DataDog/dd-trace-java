package datadog.config.processor;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Runs annotation processing in-process with the processor, over sources that use the config
 * component types, which it reads from the component sources.
 */
final class Compilation {
  private static final Pattern PACKAGE = Pattern.compile("^package ([\\w.]+);", Pattern.MULTILINE);
  private static final Pattern TYPE =
      Pattern.compile(
          "^(?:public |abstract |final )*(?:class|interface|enum) (\\w+)", Pattern.MULTILINE);

  private final List<String> errors = new ArrayList<>();

  private Compilation(List<String> errors) {
    this.errors.addAll(errors);
  }

  /**
   * Runs annotation processing only.
   *
   * @param directory an empty directory for the sources
   * @param declarations the declaration file, or {@code null} to omit the processor option
   * @param sources the sources of the compilation units
   * @return the result
   */
  static Compilation process(Path directory, Path declarations, String... sources) {
    try {
      Path sourceDirectory = Files.createDirectories(directory.resolve("src"));
      List<Path> files = new ArrayList<>();
      for (String source : sources) {
        files.add(write(sourceDirectory, source));
      }
      List<String> options =
          new ArrayList<>(
              List.of(
                  "-proc:only",
                  "-implicit:none",
                  "-sourcepath",
                  TestInputs.sourcePath(),
                  "-classpath",
                  TestInputs.classpath()));
      if (declarations != null) {
        options.add("-A" + ConfigGroupProcessor.DECLARATIONS_OPTION + "=" + declarations);
      }
      JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
      DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
      try (StandardJavaFileManager fileManager =
          compiler.getStandardFileManager(diagnostics, Locale.ROOT, UTF_8)) {
        JavaCompiler.CompilationTask task =
            compiler.getTask(
                null,
                fileManager,
                diagnostics,
                options,
                null,
                fileManager.getJavaFileObjectsFromPaths(files));
        task.setProcessors(List.of(new ConfigGroupProcessor()));
        task.call();
      }
      List<String> errors = new ArrayList<>();
      for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
        if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
          String location =
              diagnostic.getSource() == null
                  ? ""
                  : Paths.get(diagnostic.getSource().toUri()).getFileName()
                      + ":"
                      + diagnostic.getLineNumber()
                      + ": ";
          errors.add(location + diagnostic.getMessage(Locale.ROOT));
        }
      }
      return new Compilation(errors);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Copies the test declaration file where the processor reads it.
   *
   * @param directory a directory
   * @param extraKeys more keys, as JSON members of {@code supportedConfigurations}
   * @return the path of the copy, {@code metadata/supported-configurations.json}
   */
  static Path declarations(Path directory, String extraKeys) {
    try {
      String json = Files.readString(TestInputs.resource("/declarations.json"), UTF_8);
      if (!extraKeys.isEmpty()) {
        String start = "\"supportedConfigurations\": {";
        json = json.replace(start, start + "\n" + extraKeys + ",");
      }
      Path file = directory.resolve("metadata/supported-configurations.json");
      Files.createDirectories(file.getParent());
      return Files.writeString(file, json, UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path write(Path directory, String source) throws IOException {
    Matcher packageName = PACKAGE.matcher(source);
    Matcher typeName = TYPE.matcher(source);
    if (!packageName.find() || !typeName.find()) {
      throw new IllegalArgumentException("No package or type in " + source);
    }
    Path file =
        directory
            .resolve(packageName.group(1).replace('.', '/'))
            .resolve(typeName.group(1) + ".java");
    Files.createDirectories(file.getParent());
    return Files.writeString(file, source, UTF_8);
  }

  /**
   * Returns the errors.
   *
   * @return each error as {@code File.java:line: message}, or as its message alone if it has no
   *     source file
   */
  List<String> errors() {
    return this.errors;
  }
}
