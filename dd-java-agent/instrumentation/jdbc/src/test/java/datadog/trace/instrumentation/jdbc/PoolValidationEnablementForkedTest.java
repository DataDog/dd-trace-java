package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Which settings turn pool-validation muting on and off. Forked: it rebuilds the global config.
 */
// registered for the class, so the original config is saved before the first test, whether or
// not that test carries a @WithConfig
@ExtendWith(WithConfigExtension.class)
class PoolValidationEnablementForkedTest {
  @Test
  void onByDefaultWithJdbc() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
    assertTrue(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /**
   * Reporting the validation spans turns muting off.
   */
  @Test
  @WithConfig(key = "trace.jdbc.pool.report-validation-spans", value = "true")
  void reportingValidationSpansTurnsItOff() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
    assertFalse(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /**
   * Reporting the spans holds even when jdbc is enabled explicitly.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.jdbc.enabled", value = "true")
  @WithConfig(key = "trace.jdbc.pool.report-validation-spans", value = "true")
  void reportingWinsOverAnExplicitJdbcEnable() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
    assertFalse(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /**
   * Unset, muting follows jdbc, including when jdbc is the only integration enabled.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.jdbc.enabled", value = "true")
  void unsetItFollowsAnExplicitJdbcEnable() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
    assertTrue(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  @Test
  @WithConfig(key = "trace.jdbc.enabled", value = "false")
  void offWhenJdbcIsOff() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
    assertFalse(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /**
   * The old opt-out key is gone; it no longer turns muting off.
   */
  @Test
  @WithConfig(key = "trace.jdbc-pool-validation.enabled", value = "false")
  void theOldOptOutKeyHasNoEffect() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
    assertTrue(new TomcatPoolValidationInstrumentation().isEnabled());
  }
}
