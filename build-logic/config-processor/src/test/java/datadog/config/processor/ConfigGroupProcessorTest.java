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

  /** As many integration toggles as the declaration file of the repository has. */
  private static final int INTEGRATION_TOGGLES = 693;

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
  void generatesTheClassesOfAGroup() {
    Compilation compilation =
        process(
            group(
                "AIGuardConfig",
                """
                @ConfigKey(value = "DD_AI_GUARD_ENABLED", lifecycle = BUILD_TIME)
                public abstract boolean enabled();

                @ConfigKey("DD_AI_GUARD_ENDPOINT")
                @Nullable
                abstract String configuredEndpoint();

                @ConfigKey("DD_AI_GUARD_TIMEOUT")
                public abstract int timeout();

                @ConfigKeyFamily(value = "DD_TRACE_{name}_ENABLED", lifecycle = BUILD_TIME)
                abstract KeyFamily<Boolean> integrationToggles();

                @Derived
                public String endpoint() {
                  return configuredEndpoint() == null ? "default" : configuredEndpoint();
                }
                """));

    assertThat(compilation.errors()).isEmpty();
    assertThat(compilation.source("test.AIGuardConfigDescriptor"))
        .contains(
            """
            @Generated
            final class AIGuardConfigDescriptor implements GroupDescriptor<AIGuardConfig> {
              static final KeySpec<Boolean> ENABLED =
                  KeySpec.builder("DD_AI_GUARD_ENABLED", Conversion.BOOLEAN)
                      .defaultValue(false)
                      .lifecycle(BUILD_TIME)
                      .binding("AIGuardConfig.enabled()")
                      .build();
              static final KeySpec<String> CONFIGURED_ENDPOINT =
                  KeySpec.builder("DD_AI_GUARD_ENDPOINT", Conversion.STRING)
                      .lifecycle(RUNTIME)
                      .binding("AIGuardConfig.configuredEndpoint()")
                      .build();
            """,
            """
              static final FamilySpec<Boolean> INTEGRATION_TOGGLES =
                  FamilySpec.builder("DD_TRACE_{name}_ENABLED", Conversion.BOOLEAN)
                      .member(
                          "DD_TRACE_KAFKA_ENABLED",
                          "DD_TRACE_INTEGRATION_KAFKA_ENABLED",
                          "DD_INTEGRATION_KAFKA_ENABLED")
                      .member(
                          "DD_TRACE_OPENAI_ENABLED",
                          "DD_TRACE_INTEGRATION_OPENAI_ENABLED",
                          "DD_INTEGRATION_OPENAI_ENABLED")
                      .lifecycle(BUILD_TIME)
                      .binding("AIGuardConfig.integrationToggles()")
                      .build();

              private static final List<KeySpec<?>> KEYS =
                  unmodifiableList(asList(ENABLED, CONFIGURED_ENDPOINT, TIMEOUT));
              private static final List<FamilySpec<?>> FAMILIES = singletonList(INTEGRATION_TOGGLES);
            """,
            """
              public AIGuardConfig create(Config config) {
                return isBuildTime(config)
                    ? new AIGuardConfigBuildTimeImpl(config)
                    : new AIGuardConfigImpl(config);
              }
            """,
            """
              public void readDerivedValues(AIGuardConfig group) {
                group.endpoint();
              }
            """)
        .doesNotContain("DD_TRACE_EXPERIMENTAL_FEATURES_ENABLED");
    assertThat(compilation.source("test.AIGuardConfigImpl"))
        .contains(
            """
            @Generated
            final class AIGuardConfigImpl extends AIGuardConfig {
            """,
            """
              AIGuardConfigImpl(Config config) {
                Staging staging = new Staging(config);
                this.enabled = staging.enabled;
                this.configuredEndpoint = staging.configuredEndpoint;
                this.timeout = staging.timeout;
                this.integrationToggles = staging.integrationToggles;
                this.endpoint = staging.endpoint();
              }
            """,
            """
              @Nullable
              @Override
              String configuredEndpoint() {
                return this.configuredEndpoint;
              }
            """,
            """
              @Generated
              private static final class Staging extends AIGuardConfig {
                final boolean enabled;
                @Nullable final String configuredEndpoint;
                final int timeout;
                final KeyFamily<Boolean> integrationToggles;
                private String endpoint;
                private boolean endpointComputed;

                Staging(Config config) {
                  this.enabled = resolve(config, ENABLED);
                  this.configuredEndpoint = resolve(config, CONFIGURED_ENDPOINT);
                  this.timeout = resolve(config, TIMEOUT);
                  this.integrationToggles = family(config, INTEGRATION_TOGGLES);
                }
            """,
            """
                @Override
                public String endpoint() {
                  if (!this.endpointComputed) {
                    String value = super.endpoint();
                    if (value == null) {
                      throw new NullPointerException(
                          "AIGuardConfig.endpoint() returned null but is not annotated @Nullable");
                    }
                    this.endpoint = value;
                    this.endpointComputed = true;
                  }
                  return this.endpoint;
                }
            """);
    assertThat(compilation.source("test.AIGuardConfigBuildTimeImpl"))
        .contains(
            """
            @Generated
            final class AIGuardConfigBuildTimeImpl extends AIGuardConfig {
            """,
            """
              @Override
              public int timeout() {
                throw runtimeKeyAtBuildTime(TIMEOUT);
              }
            """,
            """
              @Override
              public synchronized String endpoint() {
                if (!this.endpointComputed) {
            """,
            """
                return describe("AIGuardConfig", ENABLED, this.enabled);
            """);
  }

  @Test
  void compilesGeneratedCodeForEveryValueTypeForJava8() {
    StringBuilder libraries = new StringBuilder();
    for (int i = 0; i < INTEGRATION_TOGGLES; i++) {
      libraries.append(
          """
          "DD_TRACE_LIB%1$d_ENABLED": [{"version": "A", "type": "boolean", "default": "true",
            "aliases": ["DD_TRACE_INTEGRATION_LIB%1$d_ENABLED", "DD_INTEGRATION_LIB%1$d_ENABLED"]}],
          """
              .formatted(i));
    }
    libraries.append(
        """
        "DD_GITHUB_TOKEN": [{"version": "A", "type": "string", "default": null,
          "aliases": ["DD_GH_TOKEN"], "sensitive": true}],
        "DD_HOSTS": [{"version": "A", "type": "array", "default": "[\\"a\\", \\"b\\"]", "aliases": []}],
        "DD_NAMES": [{"version": "A", "type": "array", "default": "a, b", "aliases": []}],
        "DD_RATIO": [{"version": "A", "type": "decimal", "default": "0.5", "aliases": []}]\
        """);
    // The family also matches the two toggles of the test declaration file.
    int chunks =
        (INTEGRATION_TOGGLES + 2 + GroupWriter.MEMBERS_PER_METHOD - 1)
            / GroupWriter.MEMBERS_PER_METHOD;
    Path declarations = Compilation.declarations(this.directory, libraries.toString());

    Compilation compilation =
        Compilation.compile(
            this.directory,
            declarations,
            HEADER.replace("import javax", "import datadog.config.IntegerRangeSet;\nimport javax")
                + """
                import datadog.config.ValueParser;
                import java.util.List;
                import java.util.Map;
                import java.util.Set;

                @ConfigGroup(lifecycle = BUILD_TIME)
                public abstract class KitchenSinkConfig {
                  static final int TIMEOUT = 1;

                  public static final ConfigGroupKey<KitchenSinkConfig> KITCHEN_SINK_CONFIG_DESC = KitchenSinkConfigDescriptor.INSTANCE;

                  @ConfigKey("DD_AI_GUARD_ENABLED") public abstract boolean enabled();
                  @ConfigKey("DD_AI_GUARD_TIMEOUT") abstract long timeout();
                  @ConfigKey("DD_RATE") abstract float rate();
                  @ConfigKey("DD_RATIO") abstract Double ratio();
                  @ConfigKey(value = "DD_API_KEY", lifecycle = RUNTIME) @Nullable abstract String apiKey();
                  @ConfigKey("DD_MODE") abstract Mode mode();
                  @ConfigKey("DD_STATUSES") abstract IntegerRangeSet statuses();
                  @ConfigKey("DD_ITEMS") abstract List<String> items();
                  @ConfigKey("DD_NAMES") abstract Set<String> names();
                  @ConfigKey(value = "DD_HEADERS", resolution = MERGE) abstract Map<String, String> headers();
                  @ConfigKey(value = "DD_SITE", parser = SiteParser.class) abstract Site site();
                  @ConfigKey(value = "DD_HOSTS", parser = SiteParser.class) abstract Site hosts();
                  @ConfigKey("DD_PORT") @Nullable abstract Integer keys();
                  @ConfigKeyFamily("DD_TRACE_{name}_ENABLED") abstract KeyFamily<Boolean> family();
                  @ConfigKeyFamily("DD_TRACE_{name}_ENABLED") abstract KeyFamily<String> experimental();
                  @ConfigKeyFamily("DD_{name}_TOKEN") abstract KeyFamily<String> tokens();

                  @Derived @Nullable String derived() { return null; }
                  @Derived boolean openAi() { return family().get("openai", true); }
                  @Derived boolean derivedComputed() { return openAi(); }

                  enum Mode { SAFE_FAST, SLOW }

                  static final class Site {}

                  public static final class SiteParser implements ValueParser<Site> {
                    @Override
                    public Site parse(String value) {
                      return new Site();
                    }
                  }
                }
                """);

    assertThat(compilation.errors()).isEmpty();
    assertThat(compilation.success()).isTrue();
    assertThat(compilation.compiled("test.KitchenSinkConfigImpl")).isTrue();
    assertThat(compilation.compiled("test.KitchenSinkConfigBuildTimeImpl")).isTrue();
    String descriptor = compilation.source("test.KitchenSinkConfigDescriptor");
    assertThat(descriptor)
        .contains(
            "import datadog.trace.api.internal.Generated;",
            ".defaultValue(10000L)",
            ".defaultValue(1.0f)",
            ".defaultValue(0.5)",
            ".aliases(\"DD_APP_KEY\")",
            ".sensitive(true)",
            "KeySpec.builder(\"DD_MODE\", Conversion.enumOf(Mode.class))",
            ".defaultValue(Mode.SAFE_FAST)",
            ".defaultValue(IntegerRangeSet.of(parseIntegerRangeSet(\"400-499\")))",
            ".defaultValue(unmodifiableList(asList(\"main\", \"test\")))",
            ".defaultValue(unmodifiableSet(new LinkedHashSet<>(asList(\"a\", \"b\"))))",
            "Conversion.map(MapFormat.KEY_VALUE)",
            ".defaultValue(emptyMap())",
            ".resolution(MERGE)",
            "Conversion.parsedBy(new SiteParser())",
            ".defaultValue(new SiteParser().parse(\"datadoghq.com\"))",
            ".defaultValue(new SiteParser().parse(\"a,b\"))",
            "static final KeySpec<Integer> KEYS_2 =",
            "static final FamilySpec<Boolean> FAMILY = familySpec();",
            "familyMembers" + (chunks - 1) + "(builder);",
            "builder.member(\n        \"DD_TRACE_LIB" + (INTEGRATION_TOGGLES - 1) + "_ENABLED\",",
            "FamilySpec.builder(\"DD_TRACE_{name}_ENABLED\", Conversion.STRING)\n"
                + "          .member(\"DD_TRACE_EXPERIMENTAL_FEATURES_ENABLED\")",
            ".member(\"DD_GITHUB_TOKEN\", true, \"DD_GH_TOKEN\")")
        .doesNotContain("familyMembers" + chunks);
    assertThat(compilation.source("test.KitchenSinkConfigImpl"))
        .contains(
            "this.timeout = resolve(config, KitchenSinkConfigDescriptor.TIMEOUT);",
            "this.family = ConfigInternals.family(config, FAMILY);",
            "@Nullable private String derived;",
            "private boolean derivedComputed2;",
            "private boolean derivedComputedComputed;",
            """
                String derived() {
                  if (!this.derivedComputed2) {
                    String value = super.derived();
                    this.derived = value;
                    this.derivedComputed2 = true;
                  }
                  return this.derived;
                }
            """,
            """
                boolean openAi() {
                  if (!this.openAiComputed) {
                    boolean value = super.openAi();
                    this.openAi = value;
                    this.openAiComputed = true;
                  }
                  return this.openAi;
                }
            """);
    assertThat(compilation.source("test.KitchenSinkConfigBuildTimeImpl"))
        .contains("throw runtimeKeyAtBuildTime(API_KEY);");
  }

  @Test
  void generatesTheDefaultOfAKeyFromItsDefaultMethod() {
    Compilation compilation =
        Compilation.compile(
            this.directory,
            this.declarations,
            group(
                "TestConfig",
                """
                @ConfigKey(value = "DD_PORT", defaultMethod = "defaultPort")
                abstract int port();

                @ConfigKey(value = "DD_SITE", defaultMethod = "defaultSite")
                abstract String site();

                static int defaultPort() {
                  return 8126;
                }

                static String defaultSite() {
                  return "datad0g.com";
                }
                """));

    assertThat(compilation.errors()).isEmpty();
    assertThat(compilation.success()).isTrue();
    assertThat(compilation.source("test.TestConfigDescriptor"))
        .contains(
            """
              static final KeySpec<Integer> PORT =
                  KeySpec.builder("DD_PORT", Conversion.INTEGER)
                      .defaultValue(TestConfig.defaultPort())
                      .lifecycle(RUNTIME)
            """,
            """
              static final KeySpec<String> SITE =
                  KeySpec.builder("DD_SITE", Conversion.STRING)
                      .defaultValue(TestConfig.defaultSite())
                      .lifecycle(RUNTIME)
            """)
        .doesNotContain("datadoghq.com");
  }

  @Test
  void resolvesTheKeysOfAGroupWithoutDerivedValuesInItsConstructor() {
    Compilation compilation =
        Compilation.compile(
            this.directory,
            this.declarations,
            group("TestConfig", "@ConfigKey(\"DD_SITE\") abstract String site();"));

    assertThat(compilation.errors()).isEmpty();
    assertThat(compilation.source("test.TestConfigImpl"))
        .contains(
            """
              TestConfigImpl(Config config) {
                this.site = resolve(config, SITE);
              }
            """)
        .doesNotContain("Staging");
  }

  @Test
  void namesTheStagingClassAfterNoTypeOfTheGroup() {
    Compilation compilation =
        Compilation.compile(
            this.directory,
            this.declarations,
            group(
                "Staging",
                """
                @ConfigKey("DD_SITE") abstract String site();
                @Derived String host() { return site(); }
                """),
            group(
                "TestConfig",
                """
                @ConfigKey("DD_MODE") abstract Staging mode();
                @Derived boolean slow() { return mode() == Staging.SLOW; }
                enum Staging { SAFE_FAST, SLOW }
                """));

    assertThat(compilation.errors()).isEmpty();
    assertThat(compilation.source("test.StagingImpl"))
        .contains(
            "Staging2 staging = new Staging2(config);",
            "private static final class Staging2 extends Staging {");
    assertThat(compilation.source("test.TestConfigImpl"))
        .contains("Staging mode() {", "private static final class Staging2 extends TestConfig {");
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
            "The option -Adatadog.config.declarations is not set: apply the"
                + " dd-trace-java.config-groups plugin, or pass the path of the declaration file.");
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
