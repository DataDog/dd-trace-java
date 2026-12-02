package datadog.config.internal;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Lifecycle.RUNTIME;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class FamilySpecTest {
  private static final String PATTERN = "DD_TRACE_{name}_ENABLED";

  @Test
  void hasNoMemberRuntimeLifecycleAndNoBindingByDefault() {
    FamilySpec<Boolean> spec = FamilySpec.builder(PATTERN, Conversion.BOOLEAN).build();

    assertEquals(PATTERN, spec.pattern());
    assertEquals(RUNTIME, spec.lifecycle());
    assertNull(spec.binding());
    assertEquals(emptyList(), new ArrayList<>(spec.members()));
  }

  @Test
  void declaresMembersWithTheirAliasesAndSensitivity() {
    FamilySpec<Boolean> spec = toggles();

    List<KeySpec<Boolean>> members = new ArrayList<>(spec.members());
    assertEquals(2, members.size());
    KeySpec<Boolean> kafka = members.get(0);
    assertEquals("DD_TRACE_KAFKA_ENABLED", kafka.name());
    assertArrayEquals(
        new String[] {"DD_TRACE_INTEGRATION_KAFKA_ENABLED", "DD_INTEGRATION_KAFKA_ENABLED"},
        kafka.aliases());
    assertSame(Conversion.BOOLEAN, kafka.conversion());
    assertEquals(BUILD_TIME, kafka.lifecycle());
    assertEquals("InstrumentationConfig.integrationToggles()", kafka.binding());
    assertNull(kafka.defaultValue());
    assertFalse(kafka.sensitive());
    assertEquals("DD_TRACE_GRPC_ENABLED", members.get(1).name());
    assertEquals(0, members.get(1).aliases().length);
    assertTrue(members.get(1).sensitive());
    assertSame(kafka, spec.member("DD_TRACE_KAFKA_ENABLED"));
    Collection<KeySpec<Boolean>> unmodifiable = spec.members();
    assertThrows(UnsupportedOperationException.class, unmodifiable::clear);
  }

  @Test
  void buildsKeysFromThePattern() {
    assertEquals("DD_TRACE_AKKA_HTTP_ENABLED", toggles().key("AKKA_HTTP"));
  }

  @Test
  void specifiesUndeclaredMembersLikeTheFamily() {
    FamilySpec<Boolean> spec = toggles();

    assertNull(spec.member("DD_TRACE_UNKNOWN_ENABLED"));
    KeySpec<Boolean> unknown = spec.undeclaredMember("DD_TRACE_UNKNOWN_ENABLED");
    assertEquals("DD_TRACE_UNKNOWN_ENABLED", unknown.name());
    assertEquals(0, unknown.aliases().length);
    assertSame(Conversion.BOOLEAN, unknown.conversion());
    assertEquals(BUILD_TIME, unknown.lifecycle());
    assertEquals("InstrumentationConfig.integrationToggles()", unknown.binding());
    assertFalse(unknown.sensitive());
  }

  @Test
  void keepsTheLastDeclarationOfAMember() {
    FamilySpec<Boolean> spec =
        FamilySpec.builder(PATTERN, Conversion.BOOLEAN)
            .member("DD_TRACE_KAFKA_ENABLED", true, "DD_KAFKA_ENABLED")
            .member("DD_TRACE_KAFKA_ENABLED")
            .build();

    KeySpec<Boolean> kafka = spec.member("DD_TRACE_KAFKA_ENABLED");
    assertEquals(0, kafka.aliases().length);
    assertFalse(kafka.sensitive());
  }

  @ParameterizedTest
  @ValueSource(strings = {"DD_TRACE_ENABLED", "DD_TRACE_{name}_{name}_ENABLED"})
  void refusesPatternsWithoutExactlyOneName(String pattern) {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class, () -> FamilySpec.builder(pattern, Conversion.BOOLEAN));
    assertEquals(
        "Family pattern " + pattern + " must hold {name} exactly once", exception.getMessage());
  }

  @TableTest({
    "scenario     | key                    ",
    "other prefix | DD_OTHER_KAFKA_ENABLED ",
    "other suffix | DD_TRACE_KAFKA_DISABLED",
    "empty name   | DD_TRACE__ENABLED      ",
    "shorter      | DD_TRACE_ENABLED       "
  })
  void refusesMembersOutOfThePattern(String key) {
    FamilySpec.Builder<Boolean> builder = FamilySpec.builder(PATTERN, Conversion.BOOLEAN);

    IllegalArgumentException exception =
        assertThrows(IllegalArgumentException.class, () -> builder.member(key));
    assertEquals(key + " does not match " + PATTERN, exception.getMessage());
  }

  private static FamilySpec<Boolean> toggles() {
    return FamilySpec.builder(PATTERN, Conversion.BOOLEAN)
        .member(
            "DD_TRACE_KAFKA_ENABLED",
            "DD_TRACE_INTEGRATION_KAFKA_ENABLED",
            "DD_INTEGRATION_KAFKA_ENABLED")
        .member("DD_TRACE_GRPC_ENABLED", true)
        .lifecycle(BUILD_TIME)
        .binding("InstrumentationConfig.integrationToggles()")
        .build();
  }
}
