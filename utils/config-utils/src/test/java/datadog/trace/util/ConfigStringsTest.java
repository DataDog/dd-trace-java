package datadog.trace.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ConfigStringsTest {

  /** Dotted capital I (U+0130) that a Turkish-locale {@code toUpperCase()} produces from 'i'. */
  private static final char DOTTED_CAPITAL_I = 'İ';

  @Test
  void toEnvVarUppercasesLowerIToAsciiIOnTurkishLocale() {
    // Turkish is the locale where a locale-sensitive toUpperCase() maps 'i' -> 'İ'
    // Forcing it as the default locale here proves the conversions are
    // locale-independent (pinned to Locale.ROOT) rather than relying on the machine's locale.
    Locale previousDefault = Locale.getDefault();
    Locale.setDefault(new Locale("tr", "TR"));
    try {
      String result = ConfigStrings.toEnvVar("dd.profiling.i");

      // Must be the plain ASCII 'I' (U+0049), not the Turkish dotted 'İ' (U+0130).
      assertEquals("DD_PROFILING_I", result);
      assertFalse(
          result.indexOf(DOTTED_CAPITAL_I) >= 0,
          "env var name must not contain the dotted capital I (U+0130)");
    } finally {
      Locale.setDefault(previousDefault);
    }
  }

  @TableTest({
    "scenario           | key                        | canonical                  ",
    "property name      | api-key                    | DD_API_KEY                 ",
    "dotted property    | profiling.proxy.password   | DD_PROFILING_PROXY_PASSWORD",
    "dd system property | dd.api-key                 | DD_API_KEY                 ",
    "raw env var        | DD_API_KEY                 | DD_API_KEY                 ",
    "alias env var      | DD_APP_KEY                 | DD_APP_KEY                 ",
    "otel property      | otel.exporter.otlp.headers | OTEL_EXPORTER_OTLP_HEADERS ",
    "otel env var       | OTEL_EXPORTER_OTLP_HEADERS | OTEL_EXPORTER_OTLP_HEADERS ",
    "non-dd env var     | AWS_LAMBDA_FUNCTION_NAME   | DD_AWS_LAMBDA_FUNCTION_NAME"
  })
  void canonicalizesKeysToEnvVarForm(String key, String canonical) {
    assertEquals(canonical, ConfigStrings.toCanonicalEnvVar(key));
  }

  @TableTest({
    "scenario          | value      | splitOnWhitespace | items   ",
    "commas            | 'ab,cd'    | false             | [ab, cd]",
    "whitespace        | 'ab cd'    | true              | [ab, cd]",
    "kept whitespace   | 'ab cd'    | false             | [ab cd] ",
    "duplicates        | 'ab,cd,ab' | false             | [ab, cd]",
    "single characters | 'a,bc,d'   | false             | [bc]    ",
    "empty items       | ',,ab,,'   | false             | [ab]    ",
    "empty             | ''         | true              | []      "
  })
  void parseSetOfItemsSplitsDistinctItems(
      String value, boolean splitOnWhitespace, List<String> items) {
    assertEquals(
        new ArrayList<>(items),
        new ArrayList<>(ConfigStrings.parseSetOfItems(value, splitOnWhitespace)));
  }
}
