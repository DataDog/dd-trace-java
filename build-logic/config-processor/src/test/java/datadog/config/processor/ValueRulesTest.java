package datadog.config.processor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Checks the parsing rules that the processor copies from the config component against the
 * component's {@code ValueParsing}, compiled from its source.
 */
class ValueRulesTest {
  /** The outcome of parsing an invalid value. */
  private static final String INVALID = "<invalid>";

  private static URLClassLoader loader;
  private static Class<?> valueParsing;

  enum Mode {
    SAFE_FAST,
    SLOW
  }

  @BeforeAll
  static void compileValueParsing(@TempDir Path classes)
      throws IOException, ClassNotFoundException {
    Path source = TestInputs.componentSource("datadog/config/internal/ValueParsing.java");
    int status =
        ToolProvider.getSystemJavaCompiler()
            .run(
                null,
                null,
                null,
                "-proc:none",
                "-implicit:class",
                "-sourcepath",
                TestInputs.sourcePath(),
                "-classpath",
                TestInputs.classpath(),
                "-d",
                classes.toString(),
                source.toString());
    assertThat(status).as("javac status of %s", source).isZero();
    loader = new URLClassLoader(new URL[] {classes.toUri().toURL()});
    valueParsing = loader.loadClass("datadog.config.internal.ValueParsing");
  }

  @AfterAll
  static void closeLoader() throws IOException {
    loader.close();
  }

  @ParameterizedTest
  @ValueSource(strings = {"true", "TRUE", "False", "1", "0", "yes", " true", "", "2"})
  void parsesBooleansAsTheComponent(String value) {
    assertThat(outcome(() -> ValueRules.parseBoolean(value)))
        .isEqualTo(runtime("parseBoolean", new Class<?>[] {String.class}, value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"safe/fast", "SLOW", "slow", "Safe_Fast", "safe-fast", " slow", ""})
  void readsEnumConstantsAsTheComponent(String value) {
    Object constant = INVALID;
    for (Mode mode : Mode.values()) {
      if (mode.name().equals(ValueRules.enumConstant(value))) {
        constant = mode;
      }
    }

    assertThat(constant)
        .isEqualTo(
            runtime("parseEnum", new Class<?>[] {Class.class, String.class}, Mode.class, value));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "400-499",
        "400 - 499",
        " 400-403,405,410-499 ",
        "499-400",
        "1,2,3",
        "1000",
        "400-",
        "-1",
        "1,,2",
        "a",
        "",
        "400\u2003-499"
      })
  void acceptsIntegerRangesAsTheComponent(String value) {
    assertThat(ValueRules.isIntegerRanges(value))
        .isEqualTo(
            runtime("parseIntegerRangeSet", new Class<?>[] {String.class}, value) != INVALID);
  }

  @ParameterizedTest
  @ValueSource(strings = {"a, b", " a ,b ", "a,,b", ",", "a,", "a b", "  ", ""})
  void parsesListsAsTheComponent(String value) {
    assertThat(outcome(() -> ValueRules.parseList(value)))
        .isEqualTo(runtime("parseList", new Class<?>[] {String.class, char.class}, value, ','));
  }

  /** Calls a method of the component's {@code ValueParsing}. */
  private static Object runtime(String method, Class<?>[] parameterTypes, Object... arguments) {
    return outcome(() -> {
      try {
        return valueParsing.getMethod(method, parameterTypes).invoke(null, arguments);
      } catch (InvocationTargetException e) {
        if (e.getCause() instanceof RuntimeException cause) {
          throw cause;
        }
        throw new AssertionError(e.getCause());
      }
    });
  }

  /** Returns the result of a parse, or {@link #INVALID} if it rejects the value. */
  private static Object outcome(Callable<?> parse) {
    try {
      return parse.call();
    } catch (IllegalArgumentException e) {
      return INVALID;
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }
}
