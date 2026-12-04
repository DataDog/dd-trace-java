package datadog.config.processor;

import static datadog.config.processor.Names.CONFIG_GROUP;
import static datadog.config.processor.Names.CONFIG_KEY;
import static datadog.config.processor.Names.CONFIG_KEY_FAMILY;
import static datadog.config.processor.Names.DERIVED;
import static java.util.Arrays.asList;
import static java.util.Collections.singleton;
import static java.util.Collections.unmodifiableSet;
import static javax.tools.Diagnostic.Kind.ERROR;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;

/**
 * Generates the descriptor and the two implementations of each {@code @ConfigGroup} class, after
 * checking it against the declaration file that the {@value #DECLARATIONS_OPTION} option names.
 *
 * <p>Each generated class depends on its group only, so the processor is isolating for Gradle
 * incremental compilation.
 */
public final class ConfigGroupProcessor extends AbstractProcessor {
  /** The processor option naming the declaration file. */
  public static final String DECLARATIONS_OPTION = "datadog.config.declarations";

  private static final Set<String> ANNOTATIONS =
      unmodifiableSet(new HashSet<>(asList(CONFIG_GROUP, CONFIG_KEY, CONFIG_KEY_FAMILY, DERIVED)));

  private final Set<String> processed = new HashSet<>();
  private GroupAnalyzer analyzer;
  private GroupWriter writer;
  private boolean unavailable;

  @Override
  public Set<String> getSupportedAnnotationTypes() {
    return ANNOTATIONS;
  }

  @Override
  public Set<String> getSupportedOptions() {
    return singleton(DECLARATIONS_OPTION);
  }

  @Override
  public SourceVersion getSupportedSourceVersion() {
    return SourceVersion.latestSupported();
  }

  @Override
  public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
    for (TypeElement annotation : annotations) {
      String name = annotation.getQualifiedName().toString();
      if (name.equals(CONFIG_GROUP)) {
        for (Element element : round.getElementsAnnotatedWith(annotation)) {
          if (element instanceof TypeElement) {
            TypeElement group = (TypeElement) element;
            if (this.processed.add(group.getQualifiedName().toString())) {
              process(group);
            }
          }
        }
      } else {
        for (Element element : round.getElementsAnnotatedWith(annotation)) {
          if (element instanceof ExecutableElement && analyzer() != null) {
            this.analyzer.checkEnclosed(
                (ExecutableElement) element, annotation.getSimpleName().toString());
          }
        }
      }
    }
    return false;
  }

  private void process(TypeElement type) {
    if (analyzer() == null) {
      return;
    }
    Group group = this.analyzer.analyze(type);
    if (group == null) {
      return;
    }
    for (Map.Entry<String, String> source : this.writer.write(group).entrySet()) {
      write(source.getKey(), source.getValue(), type);
    }
  }

  /** Returns the analyzer, reading the declaration file first, or null if it cannot be read. */
  private GroupAnalyzer analyzer() {
    if (this.analyzer != null || this.unavailable) {
      return this.analyzer;
    }
    String path = this.processingEnv.getOptions().get(DECLARATIONS_OPTION);
    if (path == null) {
      this.unavailable = true;
      error(
          "The option -A%s is not set: apply the dd-trace-java.config-groups plugin, or pass the"
              + " path of the declaration file.",
          DECLARATIONS_OPTION);
      return null;
    }
    Declarations declarations;
    try {
      declarations = Declarations.read(Paths.get(path));
    } catch (IOException | IllegalArgumentException e) {
      this.unavailable = true;
      error("Cannot read the declaration file %s: %s", path, e.getMessage());
      return null;
    }
    Elements elements = this.processingEnv.getElementUtils();
    this.analyzer =
        new GroupAnalyzer(
            elements,
            this.processingEnv.getTypeUtils(),
            this.processingEnv.getMessager(),
            declarations);
    this.writer = new GroupWriter(elements);
    return this.analyzer;
  }

  private void write(String name, String source, TypeElement group) {
    try (Writer out = this.processingEnv.getFiler().createSourceFile(name, group).openWriter()) {
      out.write(source);
    } catch (IOException e) {
      error("Cannot write %s: %s", name, e.getMessage());
    }
  }

  private void error(String format, Object... args) {
    this.processingEnv.getMessager().printMessage(ERROR, String.format(format, args));
  }
}
