package datadog.trace.instrumentation.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Which settings turn pool-validation muting on and off. Forked: it rebuilds the global config. */
// registered for the class, so the original config is saved before the first test, whether or
// not that test carries a @WithConfig
@ExtendWith(WithConfigExtension.class)
class PoolValidationEnablementForkedTest {

  @Test
  void onByDefaultWithJdbc() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
    assertTrue(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  @Test
  @WithConfig(key = "trace.jdbc-pool-validation.enabled", value = "false")
  void theOptOutTurnsItOff() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
    assertFalse(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /** The pool-specific opt-out holds even when jdbc is enabled explicitly. */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.jdbc.enabled", value = "true")
  @WithConfig(key = "trace.jdbc-pool-validation.enabled", value = "false")
  void theOptOutWinsOverAnExplicitJdbcEnable() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
    assertFalse(new TomcatPoolValidationInstrumentation().isEnabled());
  }

  /** Unset, it follows jdbc, including when jdbc is the only integration enabled. */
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
}
