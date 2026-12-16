package datadog.trace.api.debugger;

import static datadog.trace.api.debugger.ThirdPartyLibrariesConfig.THIRD_PARTY_LIBRARIES_CONFIG_DESC;
import static java.util.Collections.emptySet;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.config.test.TestConfigs;
import java.util.LinkedHashSet;
import java.util.List;
import javax.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ThirdPartyLibrariesConfigTest {
  @Test
  void readsTheDeclaredDefaults() {
    ThirdPartyLibrariesConfig config = TestConfigs.create(THIRD_PARTY_LIBRARIES_CONFIG_DESC);

    assertEquals(emptySet(), config.includes());
    assertEquals(emptySet(), config.excludes());
    assertEquals(emptySet(), config.shadingIdentifiers());
  }

  @TableTest({
    "scenario                | key        | alias | expected  ",
    "key                     | 'a.b, c.d' |       | [a.b, c.d]",
    "detection alias         |            | e.f   | [e.f]     ",
    "key wins over the alias | a.b        | e.f   | [a.b]     "
  })
  void readsTheIncludesAndExcludes(
      @Nullable String key, @Nullable String alias, List<String> expected) {
    ThirdPartyLibrariesConfig config =
        TestConfigs.create(
            THIRD_PARTY_LIBRARIES_CONFIG_DESC,
            "DD_THIRD_PARTY_INCLUDES",
            key,
            "DD_THIRD_PARTY_DETECTION_INCLUDES",
            alias,
            "DD_THIRD_PARTY_EXCLUDES",
            key,
            "DD_THIRD_PARTY_DETECTION_EXCLUDES",
            alias);

    assertEquals(new LinkedHashSet<>(expected), config.includes());
    assertEquals(new LinkedHashSet<>(expected), config.excludes());
  }

  @TableTest({
    "scenario      | value     | expected",
    "blank         | ' '       | []      ",
    "trimmed items | ' a , b ' | [a, b]  ",
    "duplicates    | 'a,b,a'   | [a, b]  "
  })
  void splitsTheShadingIdentifiers(String value, List<String> expected) {
    ThirdPartyLibrariesConfig config =
        TestConfigs.create(
            THIRD_PARTY_LIBRARIES_CONFIG_DESC, "DD_THIRD_PARTY_SHADING_IDENTIFIERS", value);

    assertEquals(new LinkedHashSet<>(expected), config.shadingIdentifiers());
  }
}
