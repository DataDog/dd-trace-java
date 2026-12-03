package datadog.config.internal;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.FLEET_STABLE_CONFIG;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Resolution.FIRST;
import static datadog.config.Resolution.FIRST_NOT_BLANK;
import static datadog.config.Resolution.MERGE;
import static datadog.config.internal.TestSources.source;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.ConfigOrigin;
import datadog.config.IntegerRangeSet;
import datadog.config.RecordingDiagnostics;
import datadog.config.Resolution;
import datadog.config.source.ConfigSource;
import datadog.config.test.RecordingConfigReporter;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class ConfigResolverTest {
  private static final String KEY = "DD_KEY";

  private final RecordingConfigReporter reporter = new RecordingConfigReporter();
  private final RecordingDiagnostics diagnostics = new RecordingDiagnostics();

  @TableTest({
    "scenario                | resolution      | high     | low | expected",
    "highest precedence wins | FIRST           | high     | low | high    ",
    "lower source when unset | FIRST           |          | low | low     ",
    "default when unset      | FIRST           |          |     | default ",
    "blank value wins        | FIRST           | ''       | low | ''      ",
    "blank value skipped     | FIRST_NOT_BLANK | '  '     | low | low     ",
    "default when all blank  | FIRST_NOT_BLANK | '  '     | ''  | default ",
    "value kept untrimmed    | FIRST_NOT_BLANK | ' high ' | low | ' high '"
  })
  void picksHighestPrecedenceValue(
      Resolution resolution, String high, String low, String expected) {
    KeySpec<String> spec =
        KeySpec.builder(KEY, Conversion.STRING)
            .defaultValue("default")
            .resolution(resolution)
            .build();

    String value = resolver(source(JVM_PROP, KEY, high), source(ENV, KEY, low)).resolve(spec);

    assertEquals(expected, value);
  }

  @TableTest({
    "scenario           | name | alias1 | alias2 | expected",
    "name only          | name |        |        | name    ",
    "alias1 only        |      | alias1 |        | alias1  ",
    "alias2 only        |      |        | alias2 | alias2  ",
    "name over alias1   | name | alias1 |        | name    ",
    "name over alias2   | name |        | alias2 | name    ",
    "alias1 over alias2 |      | alias1 | alias2 | alias1  "
  })
  void looksUpNameThenAliasesInsideSource(
      String name, String alias1, String alias2, String expected) {
    ConfigSource source = source(ENV, KEY, name, "DD_ALIAS1", alias1, "DD_ALIAS2", alias2);

    assertEquals(expected, resolver(source).resolve(aliased()));
  }

  @Test
  void prefersAliasOfHigherSourceToNameOfLowerSource() {
    ConfigSource high = source(JVM_PROP, "DD_ALIAS2", "alias");
    ConfigSource low = source(ENV, KEY, "name");

    assertEquals("alias", resolver(high, low).resolve(aliased()));
  }

  @TableTest({
    "scenario                           | spec           | high    | low     | value      | diagnostics                                                                                                    ",
    "invalid boolean skipped            | BOOLEAN        | yes     | false   | false      | [invalid DD_KEY yes JVM_PROP IllegalArgumentException]                                                         ",
    "invalid booleans read default      | BOOLEAN        | yes     | no      | true       | [invalid DD_KEY yes JVM_PROP IllegalArgumentException, invalid DD_KEY no ENV IllegalArgumentException]         ",
    "valid boolean                      | BOOLEAN        | 0       | true    | false      | []                                                                                                             ",
    "blank boolean is unset             | BOOLEAN        | ' '     | false   | false      | []                                                                                                             ",
    "blank boolean reads default        | BOOLEAN        | ' '     |         | true       | []                                                                                                             ",
    "invalid int skipped                | INTEGER        | 4.2     | 42      | 42         | [invalid DD_KEY 4.2 JVM_PROP NumberFormatException]                                                            ",
    "invalid ints read default          | INTEGER        | x       | y       | 7          | [invalid DD_KEY x JVM_PROP NumberFormatException, invalid DD_KEY y ENV NumberFormatException]                  ",
    "valid int over invalid             | INTEGER        | 1       | x       | 1          | []                                                                                                             ",
    "blank number is unset              | INTEGER        | ' '     | 42      | 42         | []                                                                                                             ",
    "invalid long skipped               | LONG           | 4.2     | 42      | 42         | [invalid DD_KEY 4.2 JVM_PROP NumberFormatException]                                                            ",
    "invalid float skipped              | FLOAT          | abc     | 4.5     | 4.5        | [invalid DD_KEY abc JVM_PROP NumberFormatException]                                                            ",
    "invalid double skipped             | DOUBLE         | abc     | 4.5     | 4.5        | [invalid DD_KEY abc JVM_PROP NumberFormatException]                                                            ",
    "invalid enum skipped               | ENUM           | last    | merge   | MERGE      | [invalid DD_KEY last JVM_PROP IllegalArgumentException]                                                        ",
    "blank enum skipped                 | ENUM           | ''      | merge   | MERGE      | ['invalid DD_KEY  JVM_PROP IllegalArgumentException']                                                          ",
    "invalid enums read default         | ENUM           | last    | other   | FIRST      | [invalid DD_KEY last JVM_PROP IllegalArgumentException, invalid DD_KEY other ENV IllegalArgumentException]     ",
    "valid enum                         | ENUM           | merge   | first   | MERGE      | []                                                                                                             ",
    "blank skipped before conversion    | NOT_BLANK_ENUM | ' '     | merge   | MERGE      | []                                                                                                             ",
    "invalid after blank reads default  | NOT_BLANK_ENUM | ' '     | last    | FIRST      | [invalid DD_KEY last ENV IllegalArgumentException]                                                             ",
    "invalid ranges skipped             | RANGES         | 400-    | 405     | 405        | [invalid DD_KEY 400- JVM_PROP NumberFormatException]                                                           ",
    "invalid ranges read default        | RANGES         | 400-    | x       | 1-2        | [invalid DD_KEY 400- JVM_PROP NumberFormatException, invalid DD_KEY x ENV NumberFormatException]               ",
    "invalid map skipped                | MAP            | 'a:b,c' | 'a:1'   | '{a=1}'    | ['invalid DD_KEY a:b,c JVM_PROP IllegalArgumentException']                                                     ",
    "invalid parsed value skipped       | PARSED         | invalid | low     | parsed low | [invalid DD_KEY invalid JVM_PROP IllegalArgumentException]                                                     ",
    "invalid parsed values read default | PARSED         | invalid | invalid | default    | [invalid DD_KEY invalid JVM_PROP IllegalArgumentException, invalid DD_KEY invalid ENV IllegalArgumentException]",
    "parser without value reads default | NULL_PARSED    | high    | low     | default    | [invalid DD_KEY high JVM_PROP null, invalid DD_KEY low ENV null]                                               "
  })
  void skipsInvalidValuesThenReadsDefault(
      KeySpec<?> spec, String high, String low, String value, List<String> diagnostics) {
    Object resolved = resolver(source(JVM_PROP, KEY, high), source(ENV, KEY, low)).resolve(spec);

    assertEquals(value, String.valueOf(resolved));
    assertEquals(diagnostics, this.diagnostics.events);
  }

  @Test
  void reportsDefaultThenCandidatesThenValueInUse() {
    String value =
        resolver(
                source(JVM_PROP, KEY, "prop"),
                stableSource("fleet", "config-1"),
                source(ENV, KEY, "env"))
            .resolve(stringWithDefault());

    assertEquals("prop", value);
    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT default",
            "DD_KEY 2 ENV env",
            "DD_KEY 3 FLEET_STABLE_CONFIG fleet config-1",
            "DD_KEY 4 JVM_PROP prop",
            "DD_KEY 5 JVM_PROP prop"),
        this.reporter.reports());
  }

  @Test
  void growsSequenceIdForSourcesWithoutValue() {
    resolver(source(JVM_PROP, KEY, "prop"), stableSource(null, "config-1"), source(ENV, KEY, "env"))
        .resolve(stringWithDefault());

    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT default",
            "DD_KEY 2 ENV env",
            "DD_KEY 4 JVM_PROP prop",
            "DD_KEY 5 JVM_PROP prop"),
        this.reporter.reports());
  }

  @Test
  void reportsConfigIdOfValueInUse() {
    resolver(source(JVM_PROP, KEY, null), stableSource("fleet", "config-1"), source(ENV, KEY, null))
        .resolve(stringWithDefault());

    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT default",
            "DD_KEY 3 FLEET_STABLE_CONFIG fleet config-1",
            "DD_KEY 5 FLEET_STABLE_CONFIG fleet config-1"),
        this.reporter.reports());
  }

  @TableTest({
    "scenario    | spec    | high | low   | reports                                                                                 ",
    "boolean     | BOOLEAN | yes  | false | [DD_KEY 1 DEFAULT true, DD_KEY 2 ENV false, DD_KEY 3 JVM_PROP yes, DD_KEY 4 ENV false]  ",
    "number      | INTEGER | x    | 42    | [DD_KEY 1 DEFAULT 7, DD_KEY 2 ENV 42, DD_KEY 3 JVM_PROP x, DD_KEY 4 ENV 42]             ",
    "enum        | ENUM    | last | merge | [DD_KEY 1 DEFAULT FIRST, DD_KEY 2 ENV merge, DD_KEY 3 JVM_PROP last, DD_KEY 4 ENV MERGE]",
    "all invalid | INTEGER | x    | y     | [DD_KEY 1 DEFAULT 7, DD_KEY 2 ENV y, DD_KEY 3 JVM_PROP x, DD_KEY 4 DEFAULT 7]           "
  })
  void reportsFirstValidValueOrDefaultAsValueInUse(
      KeySpec<?> spec, String high, String low, List<String> reports) {
    resolver(source(JVM_PROP, KEY, high), source(ENV, KEY, low)).resolve(spec);

    assertEquals(reports, this.reporter.reports());
  }

  @Test
  void reportsDefaultOfCallWithoutConfigIdWhenNoValueIsValid() {
    KeySpec<Boolean> spec = KeySpec.builder(KEY, Conversion.BOOLEAN).defaultValue(true).build();

    Boolean value =
        resolver(
                source(JVM_PROP, KEY, null),
                stableSource("yes", "config-1"),
                source(ENV, KEY, "maybe"))
            .resolve(spec, false);

    assertFalse(value);
    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT false",
            "DD_KEY 2 ENV maybe",
            "DD_KEY 3 FLEET_STABLE_CONFIG yes config-1",
            "DD_KEY 5 DEFAULT false"),
        this.reporter.reports());
    assertEquals(
        asList(
            "invalid DD_KEY yes FLEET_STABLE_CONFIG IllegalArgumentException",
            "invalid DD_KEY maybe ENV IllegalArgumentException"),
        this.diagnostics.events);
  }

  @Test
  void reportsConfigIdOfValidValueBelowInvalidOne() {
    KeySpec<Boolean> spec = KeySpec.builder(KEY, Conversion.BOOLEAN).defaultValue(true).build();

    Boolean value =
        resolver(source(JVM_PROP, KEY, "yes"), stableSource("0", "config-1"), source(ENV, KEY, "1"))
            .resolve(spec);

    assertFalse(value);
    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT true",
            "DD_KEY 2 ENV 1",
            "DD_KEY 3 FLEET_STABLE_CONFIG 0 config-1",
            "DD_KEY 4 JVM_PROP yes",
            "DD_KEY 5 FLEET_STABLE_CONFIG false config-1"),
        this.reporter.reports());
  }

  @Test
  void reportsNoValueInUseWhenNoSourceSetsKey() {
    resolver(source(ENV, "DD_UNSET", null)).resolve(stringWithDefault());

    assertEquals(singletonList("DD_KEY 1 DEFAULT default"), this.reporter.reports());
  }

  @Test
  void reportsDefaultAsValueInUseWhenEveryValueIsBlank() {
    KeySpec<Integer> spec = KeySpec.builder(KEY, Conversion.INTEGER).defaultValue(7).build();

    Integer value = resolver(source(JVM_PROP, KEY, " "), source(ENV, KEY, "")).resolve(spec);

    assertEquals(7, value);
    assertEquals(
        asList("DD_KEY 1 DEFAULT 7", "DD_KEY 2 ENV ", "DD_KEY 3 JVM_PROP  ", "DD_KEY 4 DEFAULT 7"),
        this.reporter.reports());
    assertEquals(emptyList(), this.diagnostics.events);
  }

  @Test
  void forwardsSensitivity() {
    KeySpec<String> spec =
        KeySpec.builder(KEY, Conversion.STRING).defaultValue("default").sensitive(true).build();

    resolver(source(ENV, KEY, "secret")).resolve(spec);

    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT default sensitive",
            "DD_KEY 2 ENV secret sensitive",
            "DD_KEY 3 ENV secret sensitive"),
        this.reporter.reports());
  }

  @Test
  void forwardsSensitivityToDiagnostics() {
    KeySpec<Integer> spec = KeySpec.builder(KEY, Conversion.INTEGER).sensitive(true).build();
    KeySpec<Map<String, String>> merged =
        KeySpec.builder("DD_MERGED", Conversion.map(MapFormat.KEY_VALUE))
            .resolution(MERGE)
            .sensitive(true)
            .build();
    ConfigResolver resolver = resolver(source(ENV, KEY, "secret", "DD_MERGED", "a:b,c"));

    resolver.resolve(spec);
    resolver.resolve(merged);

    assertEquals(
        asList(
            "invalid DD_KEY secret ENV NumberFormatException sensitive",
            "invalid DD_MERGED a:b,c ENV IllegalArgumentException sensitive"),
        this.diagnostics.events);
  }

  @Test
  void mergesMapsAcrossSources() {
    Map<String, String> value =
        resolver(
                source(JVM_PROP, KEY, "b:prop,shared:prop"),
                stableSource(null, "config-1"),
                source(ENV, KEY, "a:env,shared:env"))
            .resolve(merged(MapFormat.KEY_VALUE));

    assertEquals(map("a", "env", "b", "prop", "shared", "prop"), value);
    assertThrows(UnsupportedOperationException.class, () -> value.put("c", "c"));
    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT {}",
            "DD_KEY 2 ENV {a=env, shared=env}",
            "DD_KEY 4 JVM_PROP {b=prop, shared=prop}",
            "DD_KEY 5 CALCULATED {a=env, b=prop, shared=prop}"),
        this.reporter.reports());
    assertEquals(emptyList(), this.diagnostics.events);
  }

  @Test
  void keepsOriginOfSingleMergeContributor() {
    Map<String, String> value =
        resolver(source(JVM_PROP, KEY, " "), stableSource("a:1", "config-1"), source(ENV, KEY, ""))
            .resolve(merged(MapFormat.KEY_VALUE));

    assertEquals(map("a", "1"), value);
    assertEquals(
        asList(
            "DD_KEY 1 DEFAULT {}",
            "DD_KEY 3 FLEET_STABLE_CONFIG {a=1} config-1",
            "DD_KEY 5 FLEET_STABLE_CONFIG {a=1} config-1"),
        this.reporter.reports());
  }

  @Test
  void skipsInvalidMergeContributions() {
    Map<String, String> value =
        resolver(source(JVM_PROP, KEY, "a:b,c"), source(ENV, KEY, "a:env"))
            .resolve(merged(MapFormat.KEY_VALUE));

    assertEquals(map("a", "env"), value);
    assertEquals(
        asList("DD_KEY 1 DEFAULT {}", "DD_KEY 2 ENV {a=env}", "DD_KEY 4 ENV {a=env}"),
        this.reporter.reports());
    assertEquals(
        singletonList("invalid DD_KEY a:b,c JVM_PROP IllegalArgumentException"),
        this.diagnostics.events);
  }

  @Test
  void readsDefaultWhenNothingMerges() {
    KeySpec<Map<String, String>> spec = merged(MapFormat.KEY_VALUE);

    Map<String, String> value =
        resolver(source(JVM_PROP, KEY, "a:b,c"), source(ENV, KEY, " ")).resolve(spec);

    assertEquals(emptyMap(), value);
    assertEquals(singletonList("DD_KEY 1 DEFAULT {}"), this.reporter.reports());
    assertEquals(1, this.diagnostics.events.size());
  }

  @Test
  void reportsMissingMergeDefaultAsEmptyMap() {
    KeySpec<Map<String, String>> spec =
        KeySpec.builder(KEY, Conversion.map(MapFormat.KEY_VALUE)).resolution(MERGE).build();

    assertNull(resolver(source(ENV, KEY, null)).resolve(spec));
    assertEquals(singletonList("DD_KEY 1 DEFAULT {}"), this.reporter.reports());
  }

  @Test
  void mergesOrderedMapsInEntryOrder() {
    Map<String, String> value =
        resolver(
                source(JVM_PROP, KEY, "second:prop,fourth:prop,first:prop"),
                source(ENV, KEY, "first:env,second:env,third:env"))
            .resolve(merged(MapFormat.ORDERED));

    assertEquals(asList("first", "second", "third", "fourth"), new ArrayList<>(value.keySet()));
    assertEquals(asList("prop", "prop", "env", "prop"), new ArrayList<>(value.values()));
  }

  @Test
  void mergesAliases() {
    KeySpec<Map<String, String>> spec =
        KeySpec.builder(KEY, Conversion.map(MapFormat.KEY_VALUE))
            .aliases("DD_ALIAS")
            .resolution(MERGE)
            .build();

    Map<String, String> value =
        resolver(source(JVM_PROP, KEY, "a:prop"), source(ENV, "DD_ALIAS", "b:env,c:env"))
            .resolve(spec);

    assertEquals(map("a", "prop", "b", "env", "c", "env"), value);
  }

  @Test
  void scansAndReportsEachNameOnce() {
    CountingSource source = new CountingSource(source(ENV, KEY, "yes"));
    ConfigResolver resolver = resolver(source);
    KeySpec<Boolean> spec = KeySpec.builder(KEY, Conversion.BOOLEAN).defaultValue(true).build();
    KeySpec<Boolean> otherSpec =
        KeySpec.builder(KEY, Conversion.BOOLEAN).defaultValue(false).build();

    assertTrue(resolver.resolve(spec));
    assertFalse(resolver.resolve(otherSpec));
    assertTrue(resolver.resolve(spec));

    assertEquals(singletonList(KEY), source.lookups);
    assertEquals(
        asList("DD_KEY 1 DEFAULT true", "DD_KEY 2 ENV yes", "DD_KEY 3 DEFAULT true"),
        this.reporter.reports());
    assertEquals(
        singletonList("invalid DD_KEY yes ENV IllegalArgumentException"), this.diagnostics.events);
  }

  @Test
  void scansEachNameSeparately() {
    CountingSource source = new CountingSource(source(ENV, KEY, "value"));
    ConfigResolver resolver = resolver(source);

    resolver.resolve(stringWithDefault());
    resolver.resolve(aliased());
    resolver.resolve(KeySpec.builder("DD_OTHER", Conversion.STRING).build());

    assertEquals(asList(KEY, "DD_OTHER"), source.lookups);
  }

  @Test
  void neverCachesDefaults() {
    ConfigResolver resolver = resolver(source(ENV, KEY, null));
    KeySpec<Boolean> spec = KeySpec.builder(KEY, Conversion.BOOLEAN).build();

    assertFalse(resolver.resolve(spec, false));
    assertTrue(resolver.resolve(spec, true));
    assertNull(resolver.resolve(spec));
    assertEquals(singletonList("DD_KEY 1 DEFAULT false"), this.reporter.reports());
  }

  @Test
  void readsDefaultOfCallForInvalidValues() {
    ConfigResolver resolver = resolver(source(ENV, KEY, "last"));
    KeySpec<Resolution> spec =
        KeySpec.builder(KEY, Conversion.enumOf(Resolution.class)).defaultValue(FIRST).build();

    assertEquals(MERGE, resolver.resolve(spec, MERGE));
    assertEquals(FIRST, resolver.resolve(spec));
  }

  @Test
  void readsDefaultOfCallWhenNothingMerges() {
    ConfigResolver resolver = resolver(source(ENV, KEY, null));
    Map<String, String> fallback = map("a", "fallback");

    assertEquals(fallback, resolver.resolve(merged(MapFormat.KEY_VALUE), fallback));
  }

  @Test
  void viewsRawValuesOfResolvedKeysPerSource() {
    ConfigResolver resolver =
        resolver(
            source(JVM_PROP, KEY, "prop", "DD_OTHER", "other"),
            stableSource("fleet", "config-1"),
            source(ENV, "DD_ALIAS2", "env"));
    List<ConfigSource> views = resolver.resolvedValues();
    Set<String> names = resolver.resolvedNames();

    assertNull(views.get(0).get(KEY));
    assertEquals(emptySet(), names);

    resolver.resolve(aliased());

    assertEquals(3, views.size());
    assertView(views.get(0), JVM_PROP, null, "prop");
    assertNull(views.get(0).get("DD_OTHER"));
    assertView(views.get(1), FLEET_STABLE_CONFIG, "config-1", "fleet");
    assertView(views.get(2), ENV, null, "env");
    assertNull(views.get(2).get("DD_ALIAS2"));
    assertEquals(singleton(KEY), names);
    assertThrows(UnsupportedOperationException.class, () -> views.remove(0));
    assertThrows(UnsupportedOperationException.class, () -> names.remove(KEY));
  }

  @Test
  void viewsKeysThatNoSourceSets() {
    ConfigResolver resolver = resolver(source(ENV, "DD_OTHER", "other"));

    resolver.resolve(stringWithDefault());

    assertNull(resolver.resolvedValues().get(0).get(KEY));
    assertEquals(singleton(KEY), resolver.resolvedNames());
  }

  @Test
  void resolvesViewsAsItsSources() {
    ConfigResolver resolver =
        resolver(
            source(JVM_PROP, "DD_ALIAS1", "prop"),
            stableSource(null, "config-1"),
            source(ENV, KEY, "env"));
    RecordingConfigReporter viewReporter = new RecordingConfigReporter();
    ConfigResolver viewResolver =
        new ConfigResolver(resolver.resolvedValues(), viewReporter, this.diagnostics);

    assertEquals("prop", resolver.resolve(aliased()));
    assertEquals("prop", viewResolver.resolve(aliased()));
    assertEquals(this.reporter.reports(), viewReporter.reports());
  }

  private static void assertView(
      ConfigSource source, ConfigOrigin origin, @Nullable String configId, String value) {
    assertEquals(origin, source.origin());
    assertEquals(configId, source.configId());
    assertEquals(value, source.get(KEY));
  }

  @TypeConverter
  public static KeySpec<?> toSpec(String name) {
    switch (name) {
      case "BOOLEAN":
        return KeySpec.builder(KEY, Conversion.BOOLEAN).defaultValue(true).build();
      case "INTEGER":
        return KeySpec.builder(KEY, Conversion.INTEGER).defaultValue(7).build();
      case "LONG":
        return KeySpec.builder(KEY, Conversion.LONG).defaultValue(7L).build();
      case "FLOAT":
        return KeySpec.builder(KEY, Conversion.FLOAT).defaultValue(7f).build();
      case "DOUBLE":
        return KeySpec.builder(KEY, Conversion.DOUBLE).defaultValue(7d).build();
      case "ENUM":
        return KeySpec.builder(KEY, Conversion.enumOf(Resolution.class))
            .defaultValue(FIRST)
            .build();
      case "NOT_BLANK_ENUM":
        return KeySpec.builder(KEY, Conversion.enumOf(Resolution.class))
            .defaultValue(FIRST)
            .resolution(FIRST_NOT_BLANK)
            .build();
      case "MAP":
        return KeySpec.builder(KEY, Conversion.map(MapFormat.KEY_VALUE))
            .defaultValue(singletonMap("a", "default"))
            .build();
      case "RANGES":
        BitSet bits = new BitSet();
        bits.set(1, 3);
        return KeySpec.builder(KEY, Conversion.INTEGER_RANGES)
            .defaultValue(IntegerRangeSet.of(bits))
            .build();
      case "PARSED":
        return KeySpec.builder(KEY, Conversion.parsedBy(ConfigResolverTest::parse))
            .defaultValue("default")
            .build();
      case "NULL_PARSED":
        return KeySpec.builder(KEY, Conversion.<String>parsedBy(value -> null))
            .defaultValue("default")
            .build();
      default:
        throw new IllegalArgumentException("Unknown spec " + name);
    }
  }

  private ConfigResolver resolver(ConfigSource... sources) {
    return new ConfigResolver(asList(sources), this.reporter, this.diagnostics);
  }

  private static KeySpec<String> stringWithDefault() {
    return KeySpec.builder(KEY, Conversion.STRING).defaultValue("default").build();
  }

  private static KeySpec<String> aliased() {
    return KeySpec.builder(KEY, Conversion.STRING).aliases("DD_ALIAS1", "DD_ALIAS2").build();
  }

  private static KeySpec<Map<String, String>> merged(MapFormat format) {
    return KeySpec.builder(KEY, Conversion.map(format))
        .defaultValue(emptyMap())
        .resolution(MERGE)
        .build();
  }

  private static String parse(String value) {
    if ("invalid".equals(value)) {
      throw new IllegalArgumentException("Invalid value");
    }
    return "parsed " + value;
  }

  private static ConfigSource stableSource(@Nullable String value, String configId) {
    return TestSources.stableSource(FLEET_STABLE_CONFIG, configId, KEY, value);
  }

  private static Map<String, String> map(String... keysAndValues) {
    Map<String, String> map = new HashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      map.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return map;
  }

  /** Records the names looked up in a source. */
  private static final class CountingSource implements ConfigSource {
    private final ConfigSource delegate;
    final List<String> lookups = new ArrayList<>();

    CountingSource(ConfigSource delegate) {
      this.delegate = delegate;
    }

    @Nullable
    @Override
    public String get(String name) {
      this.lookups.add(name);
      return this.delegate.get(name);
    }

    @Override
    public ConfigOrigin origin() {
      return this.delegate.origin();
    }
  }
}
