package datadog.config.processor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigGroupProcessorTest {
  private static final String HEADER =
      """
      package test;

      import static datadog.config.Lifecycle.BUILD_TIME;
      import static datadog.config.Lifecycle.RUNTIME;
      import static datadog.config.Resolution.MERGE;

      import datadog.config.ConfigGroup;
      import datadog.config.ConfigGroupKey;
      import datadog.config.ConfigKey;
      import datadog.config.ConfigKeyFamily;
      import datadog.config.Derived;
      import datadog.config.KeyFamily;
      import javax.annotation.Nullable;

      """;

  /** The number of lines of {@link #HEADER}, after which test sources start. */
  private static final int HEADER_LINES = (int) HEADER.lines().count();

  /** The line of the first member that {@link #group} adds. */
  private static final int MEMBER = HEADER_LINES + 4;

  /** A parser of the members of {@link #group}, nested in the group. */
  private static final String PARSER =
      """
      public static final class P implements datadog.config.ValueParser<String> {
        public P() {}
        public String parse(String value) { return value; }
      }\
      """;

  /** A key without declared default, whose default the method {@code defaultPort()} gives. */
  private static final String PORT_WITH_DEFAULT_METHOD =
      "@ConfigKey(value = \"DD_PORT\", defaultMethod = \"defaultPort\") abstract int port();";

  @TempDir Path directory;
  private Path declarations;

  @BeforeEach
  void copyDeclarations() {
    this.declarations = Compilation.declarations(this.directory, "");
  }

  @Test
  void reportsAnUndeclaredKey() {
    assertError(
        "@ConfigKey(\"DD_SOMETHING_ELSE\") abstract int other();",
        "DD_SOMETHING_ELSE is not declared in metadata/supported-configurations.json. Declare it"
            + " there, or fix the name.");
  }

  @Test
  void reportsADeprecatedKey() {
    assertError(
        "@ConfigKey(\"DD_OLD_FLAG\") abstract boolean flag();",
        "DD_OLD_FLAG is deprecated in metadata/supported-configurations.json; bind DD_NEW_FLAG"
            + " instead.");
  }

  @Test
  void reportsAReturnTypeIncompatibleWithTheDeclaredType() {
    assertError(
        "@ConfigKey(\"DD_AI_GUARD_ENDPOINT\") abstract int endpoint();",
        "DD_AI_GUARD_ENDPOINT is declared as string and cannot bind to int. Return String, an"
            + " enum, IntegerRangeSet or a type with a ValueParser.");
  }

  @Test
  void reportsANonNullableAccessorOfAKeyWithoutDefault() {
    assertError(
        "@ConfigKey(\"DD_AI_GUARD_ENDPOINT\") abstract String endpoint();",
        "DD_AI_GUARD_ENDPOINT has no default; annotate endpoint() with @Nullable, or compute a"
            + " default in a @Derived method.");
  }

  @Test
  void reportsAPrimitiveAccessorOfAKeyWithoutDefault() {
    assertError(
        "@ConfigKey(\"DD_PORT\") abstract int port();",
        "DD_PORT has no default; return a @Nullable Integer from port(), or compute a default in"
            + " a @Derived method.");
  }

  @Test
  void reportsANullablePrimitive() {
    assertError(
        "@ConfigKey(\"DD_AI_GUARD_TIMEOUT\") @Nullable abstract int timeout();",
        "timeout() returns the primitive int, which cannot be null; return Integer to annotate it"
            + " @Nullable.");
  }

  @Test
  void reportsADefaultThatDoesNotConvert() {
    assertError(
        "@ConfigKey(\"DD_BAD_DEFAULT\") abstract boolean bad();",
        "DD_BAD_DEFAULT declares the default \"512\", which does not convert to boolean; fix the"
            + " declaration in metadata/supported-configurations.json or the return type of"
            + " bad().");
  }

  @Test
  void reportsAnEnumDefaultWithoutConstant() {
    assertError(
        "@ConfigKey(\"DD_MODE\") abstract Mode mode();\nenum Mode { SAFE, FAST }",
        "DD_MODE declares the default \"safe/fast\", which does not convert to Mode; fix the"
            + " declaration in metadata/supported-configurations.json or the return type of"
            + " mode().");
  }

  @Test
  void reportsAKeyBoundTwiceInAGroup() {
    assertError(
        "@ConfigKey(\"DD_SITE\") abstract String site();\n"
            + "@ConfigKey(\"DD_SITE\") abstract String host();",
        MEMBER + 1,
        "DD_SITE is already bound to site() in TestConfig; bind each key once and read that"
            + " accessor.");
  }

  @Test
  void reportsMoreThanOneLifecycle() {
    assertError(
        "@ConfigKey(value = \"DD_SITE\", lifecycle = {BUILD_TIME, RUNTIME}) abstract String"
            + " site();",
        "site() declares the lifecycles BUILD_TIME, RUNTIME; declare one, or none for the"
            + " lifecycle of the group.");
  }

  @Test
  void reportsAFamilyMatchingNoKeyOfItsType() {
    assertError(
        "@ConfigKeyFamily(\"DD_TRACE_EXPERIMENTAL_{name}_ENABLED\") abstract KeyFamily<Boolean>"
            + " experimental();",
        "DD_TRACE_EXPERIMENTAL_{name}_ENABLED matches no declared boolean key; fix the pattern or"
            + " declare its keys"
            + " in metadata/supported-configurations.json.");
  }

  @Test
  void reportsAFamilyPatternWithoutName() {
    assertError(
        "@ConfigKeyFamily(\"DD_TRACE_ENABLED\") abstract KeyFamily<Boolean> toggles();",
        "DD_TRACE_ENABLED must hold {name} exactly once, where the name of a member goes.");
  }

  @Test
  void reportsAFamilyThatDoesNotReturnAKeyFamily() {
    assertError(
        "@ConfigKeyFamily(\"DD_TRACE_{name}_ENABLED\") abstract boolean toggles();",
        "toggles() must return KeyFamily<T>, with T the type of its keys.");
  }

  @Test
  void reportsAMergeOfAKeyThatIsNotAMap() {
    assertError(
        "@ConfigKey(value = \"DD_SITE\", resolution = MERGE) abstract String site();",
        "DD_SITE uses MERGE resolution, which needs a Map<String, String> accessor, not String.");
  }

  @Test
  void acceptsADefaultMethodForAKeyWithoutDefault() {
    Compilation compilation =
        process(
            group(
                "TestConfig",
                "@ConfigKey(value = \"DD_PORT\", defaultMethod = \"defaultPort\") abstract int port();\n"
                    + "static int defaultPort() { return 8126; }\n"
                    + "@ConfigKey(value = \"DD_MODE\", parser = P.class, defaultMethod = \"fast\")"
                    + " abstract long mode();\n"
                    + "static Integer fast() { return 1; }\n"
                    + "static Integer fast(int mode) { return mode; }\n"
                    + "public static final class P implements datadog.config.ValueParser<Integer> {\n"
                    + "  public Integer parse(String value) { return 1; }\n"
                    + "}"));

    assertThat(compilation.errors()).isEmpty();
  }

  @Test
  void acceptsADefaultMethodInsteadOfADeclaredDefaultThatDoesNotConvert() {
    Compilation compilation =
        process(
            group(
                "TestConfig",
                "@ConfigKey(value = \"DD_MODE\", defaultMethod = \"safe\") abstract Mode mode();\n"
                    + "static Mode safe() { return Mode.SAFE; }\n"
                    + "enum Mode { SAFE, FAST }"));

    assertThat(compilation.errors()).isEmpty();
  }

  @Test
  void reportsAMissingDefaultMethod() {
    assertError(
        PORT_WITH_DEFAULT_METHOD,
        "TestConfig has no method defaultPort(); declare it as a static method that returns"
            + " int.");
  }

  @Test
  void reportsADefaultMethodThatTheDescriptorCannotCall() {
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nint defaultPort() { return 1; }",
        "defaultMethod defaultPort() must be static: the generated descriptor calls it without an"
            + " instance.");
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nstatic int defaultPort(int port) { return port; }",
        "defaultMethod defaultPort() must not take parameters or type parameters.");
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nstatic <T> int defaultPort() { return 1; }",
        "defaultMethod defaultPort() must not take parameters or type parameters.");
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nprivate static int defaultPort() { return 1; }",
        "defaultMethod defaultPort() is not accessible from test, where the generated descriptor"
            + " calls it; make it package-private.");
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nstatic int defaultPort() throws Exception { return 1; }",
        "defaultMethod defaultPort() must not throw the checked exception Exception: the"
            + " generated descriptor calls it.");
  }

  @Test
  void reportsADefaultMethodOfAnotherType() {
    assertError(
        PORT_WITH_DEFAULT_METHOD + "\nstatic Integer defaultPort() { return 1; }",
        "defaultMethod defaultPort() must return int, the type of the values of port(), not"
            + " Integer.");
    assertError(
        "@ConfigKey(value = \"DD_MODE\", parser = P.class, defaultMethod = \"fast\")"
            + " abstract long mode();\n"
            + "static long fast() { return 1; }\n"
            + "public static final class P implements datadog.config.ValueParser<Integer> {\n"
            + "  public Integer parse(String value) { return 1; }\n"
            + "}",
        "defaultMethod fast() must return Integer, the type of the values of mode(), not long.");
  }

  @Test
  void reportsADefaultMethodThatIsOnlyAccessibleFromTheGroup() {
    List<String> errors =
        process(
                """
                package other;

                public abstract class Base {
                  protected static int defaultPort() {
                    return 1;
                  }
                }
                """,
                HEADER
                    + """
                    @ConfigGroup
                    public abstract class TestConfig extends other.Base {
                      public static final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;
                      @ConfigKey(value = "DD_PORT", defaultMethod = "defaultPort") abstract int port();
                    }
                    """)
            .errors();

    assertThat(errors)
        .containsExactly(
            "TestConfig.java:"
                + MEMBER
                + ": defaultMethod defaultPort() is not accessible from test, where the generated"
                + " descriptor calls it; make it public.");
  }

  @Test
  void acceptsAParsedValueThatTheAccessorWidens() {
    Compilation compilation =
        process(
            group(
                "TestConfig",
                "@ConfigKey(value = \"DD_MODE\", parser = P.class) abstract long mode();\n"
                    + "public static final class P implements datadog.config.ValueParser<Integer> {\n"
                    + "  public Integer parse(String value) { return 1; }\n"
                    + "}"));

    assertThat(compilation.errors()).isEmpty();
  }

  @Test
  void reportsAParsedValueThatTheAccessorCannotReturn() {
    assertError(
        "@ConfigKey(value = \"DD_MODE\", parser = P.class) abstract int mode();\n"
            + "public static final class P implements datadog.config.ValueParser<Long> {\n"
            + "  public Long parse(String value) { return 1L; }\n"
            + "}",
        "P parses Long values, which mode() cannot return.");
  }

  @Test
  void reportsAParserOfAKeyThatIsNotParsable() {
    assertError(
        "@ConfigKey(value = \"DD_AI_GUARD_ENABLED\", parser = P.class) abstract boolean enabled();\n"
            + "public static final class P implements datadog.config.ValueParser<Boolean> {\n"
            + "  public Boolean parse(String value) { return true; }\n"
            + "}",
        "DD_AI_GUARD_ENABLED is declared as boolean, which a ValueParser cannot parse; remove the"
            + " parser and return boolean or Boolean.");
  }

  @Test
  void reportsAParserThatTheDescriptorCannotCreate() {
    String key = "@ConfigKey(value = \"DD_SITE\", parser = P.class) abstract String site();\n";
    assertError(
        key + PARSER.replace("public static final class", "private static final class"),
        "P is not accessible from test, where the generated descriptor creates P; make it"
            + " public.");
    assertError(
        key + PARSER.replace("public static final class", "public final class"),
        "P must be static: the generated descriptor creates it without an enclosing instance.");
    assertError(
        key + PARSER.replace("public P() {}", "public P() throws Exception {}"),
        "P() must not throw the checked exception Exception: the generated descriptor creates"
            + " it.");
  }

  @Test
  void reportsAParserThatIsOnlyAccessibleFromTheGroup() {
    List<String> errors =
        process(
                """
                package other;

                public abstract class Base {
                  protected static final class P implements datadog.config.ValueParser<String> {
                    public P() {}

                    public String parse(String value) { return value; }
                  }
                }
                """,
                HEADER
                    + """
                    @ConfigGroup
                    public abstract class TestConfig extends other.Base {
                      public static final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;
                      @ConfigKey(value = "DD_SITE", parser = P.class) abstract String site();
                    }
                    """)
            .errors();

    assertThat(errors)
        .containsExactly(
            "TestConfig.java:"
                + MEMBER
                + ": P is not accessible from test, where the generated descriptor creates P;"
                + " make it public.");
  }

  @Test
  void reportsAParsedArrayDefaultThatIsNotAnArrayOfStrings() {
    assertError(
        "@ConfigKey(value = \"DD_BAD_ITEMS\", parser = P.class) abstract String items();\n"
            + PARSER,
        "DD_BAD_ITEMS declares the default \"[1, 2]\", which does not convert to String; fix the"
            + " declaration in metadata/supported-configurations.json or the return type of"
            + " items().");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "public static final ConfigGroupKey<TestConfig> CONFIG_DESC = TestConfigDescriptor.INSTANCE;",
        "public static final ConfigGroupKey<Object> TEST_CONFIG_DESC = null;",
        "public static final Object TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;",
        "public final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;",
        "public static ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;",
        "static final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;",
        "public static TestConfig TEST_CONFIG_DESC() { return null; }"
      })
  void reportsAMissingKey(String declaration) {
    assertSourceError(
        "TestConfig",
        """
        @ConfigGroup
        public abstract class TestConfig {
          %s
          @ConfigKey("DD_SITE") abstract String site();
        }
        """
            .formatted(declaration),
        "TestConfig must declare its key; add: public static final ConfigGroupKey<TestConfig>"
            + " TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;");
  }

  @Test
  void namesTheKeyOfAGroupWithAnAcronymAfterItsWords() {
    assertSourceError(
        "AIGuardConfig",
        """
        @ConfigGroup
        public abstract class AIGuardConfig {
          @ConfigKey("DD_SITE") abstract String site();
        }
        """,
        "AIGuardConfig must declare its key; add: public static final"
            + " ConfigGroupKey<AIGuardConfig> AI_GUARD_CONFIG_DESC = AIGuardConfigDescriptor.INSTANCE;");
  }

  @Test
  void reportsAnAccessorNamedAfterAnObjectMethod() {
    assertError(
        "@ConfigKey(\"DD_SITE\") public abstract String toString();",
        "toString() is an Object method and cannot be an accessor.");
  }

  @Test
  void reportsAGroupThatIsNotATopLevelAbstractClass() {
    assertSourceError(
        "TestConfig",
        """
        @ConfigGroup
        public class TestConfig {
          public static final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = null;
        }
        """,
        "@ConfigGroup applies to top-level abstract classes; make TestConfig one.");
  }

  @Test
  void reportsAGroupConstructorThatThrowsACheckedException() {
    assertSourceError(
        "TestConfig",
        """
        @ConfigGroup
        public abstract class TestConfig {
          TestConfig() throws Exception {}

          public static final ConfigGroupKey<TestConfig> TEST_CONFIG_DESC = TestConfigDescriptor.INSTANCE;
        }
        """,
        "TestConfig() must not throw the checked exception Exception: its generated"
            + " implementations call it.");
  }

  @ParameterizedTest
  @ValueSource(strings = {"private", "final", "static"})
  void reportsADerivedMethodThatCannotBeOverridden(String modifier) {
    assertError(
        "@Derived " + modifier + " String host() { return \"\"; }",
        "@Derived host() must not be "
            + modifier
            + ": the generated classes override it to compute it once.");
  }

  @Test
  void reportsADerivedMethodThatThrowsACheckedException() {
    assertError(
        "@Derived String host() throws java.io.IOException { return \"\"; }",
        "@Derived host() must not throw the checked exception IOException: the generated classes"
            + " override it without a throws clause.");
    assertThat(
            process(
                    group(
                        "TestConfig",
                        "@Derived String host() throws IllegalStateException { return \"\"; }"))
                .errors())
        .isEmpty();
  }

  @Test
  void reportsADerivedMethodWithParametersOrWithoutValue() {
    assertError(
        "@Derived String host(String name) { return name; }",
        "@Derived host() must not take parameters or type parameters.");
    assertError("@Derived void host() {}", "@Derived host() must return a value.");
  }

  @Test
  void reportsAnAbstractMethodThatIsNeitherAKeyNorAFamily() {
    assertError(
        "abstract String host();",
        "host() is abstract but is neither a @ConfigKey nor a @ConfigKeyFamily; bind it to a key"
            + " or give it a body.");
  }

  @Test
  void reportsABindingOutsideAGroup() {
    assertSourceError(
        "NotAGroup",
        """
        public abstract class NotAGroup {
          @ConfigKey("DD_SITE") abstract String site();
        }
        """,
        "@ConfigKey must be on a method of a @ConfigGroup class; annotate NotAGroup with"
            + " @ConfigGroup.");
  }

  @Test
  void reportsAMissingDeclarationFile() {
    List<String> errors =
        Compilation.process(
                this.directory,
                null,
                group("TestConfig", "@ConfigKey(\"DD_SITE\") abstract String site();"))
            .errors();

    assertThat(errors)
        .containsExactly(
            "The option -Adatadog.config.declarations is not set: pass the path of the"
                + " declaration file.");
  }

  private Compilation process(String... sources) {
    return Compilation.process(this.directory, this.declarations, sources);
  }

  /**
   * Asserts that a source written after {@link #HEADER} has one error, on its second line.
   *
   * @param type the simple name of the type of the source
   * @param source the source after the header
   * @param message the error message
   */
  private void assertSourceError(String type, String source, String message) {
    assertThat(process(HEADER + source).errors())
        .containsExactly(type + ".java:" + (HEADER_LINES + 2) + ": " + message);
  }

  private void assertError(String members, String message) {
    assertError(members, MEMBER, message);
  }

  private void assertError(String members, int line, String message) {
    assertThat(process(group("TestConfig", members)).errors())
        .containsExactly("TestConfig.java:" + line + ": " + message);
  }

  /**
   * Returns the source of a group with its key.
   *
   * @param name the simple name of the group
   * @param members the members after the key, the first one at line {@value #MEMBER}
   * @return the source
   */
  private static String group(String name, String members) {
    return HEADER
        + """
        @ConfigGroup
        public abstract class %1$s {
          public static final ConfigGroupKey<%1$s> %2$s = %1$sDescriptor.INSTANCE;
        %3$s}
        """
            .formatted(name, Names.keyField(name), members.indent(2));
  }
}
