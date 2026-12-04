package datadog.config.internal;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Lifecycle.RUNTIME;
import static datadog.config.Resolution.FIRST;
import static datadog.config.Resolution.FIRST_NOT_BLANK;
import static datadog.config.Resolution.MERGE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KeySpecTest {
  @Test
  void hasNoAliasNoDefaultFirstResolutionAndRuntimeLifecycleByDefault() {
    KeySpec<String> spec = KeySpec.builder("DD_SERVICE", Conversion.STRING).build();

    assertEquals("DD_SERVICE", spec.name());
    assertSame(Conversion.STRING, spec.conversion());
    assertEquals(0, spec.aliases().length);
    assertFalse(spec.sensitive());
    assertNull(spec.defaultValue());
    assertEquals(FIRST, spec.resolution());
    assertEquals(RUNTIME, spec.lifecycle());
    assertNull(spec.binding());
  }

  @Test
  void keepsBuiltProperties() {
    KeySpec<String> spec =
        KeySpec.builder("DD_API_KEY", Conversion.STRING)
            .aliases("DD_APP_KEY", "DD_APPLICATION_KEY")
            .sensitive(true)
            .defaultValue("none")
            .resolution(FIRST_NOT_BLANK)
            .lifecycle(BUILD_TIME)
            .binding("IntakeConfig.apiKey()")
            .build();

    assertArrayEquals(new String[] {"DD_APP_KEY", "DD_APPLICATION_KEY"}, spec.aliases());
    assertTrue(spec.sensitive());
    assertEquals("none", spec.defaultValue());
    assertEquals(FIRST_NOT_BLANK, spec.resolution());
    assertEquals(BUILD_TIME, spec.lifecycle());
    assertEquals("IntakeConfig.apiKey()", spec.binding());
  }

  @Test
  void mergesMaps() {
    KeySpec<Map<String, String>> spec =
        KeySpec.builder("DD_MAP", Conversion.map(MapFormat.KEY_VALUE)).resolution(MERGE).build();

    assertEquals(MERGE, spec.resolution());
  }

  @Test
  void refusesToMergeOtherValues() {
    KeySpec.Builder<List<String>> builder =
        KeySpec.builder("DD_LIST", Conversion.LIST).resolution(MERGE);

    IllegalStateException exception = assertThrows(IllegalStateException.class, builder::build);
    assertEquals(
        "Key DD_LIST cannot be merged: its conversion is not to a map", exception.getMessage());
  }
}
