package datadog.trace.instrumentation.jedis30;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Which settings turn Jedis pool-validation muting on and off. Forked: it rebuilds the global
 * config.
 */
// registered for the class, so the original config is saved before the first test, whether or
// not that test carries a @WithConfig
@ExtendWith(WithConfigExtension.class)
class PoolValidationEnablementForkedTest {
  @Test
  void onByDefaultWithJedis() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
  }

  @Test
  @WithConfig(key = "trace.redis-pool-validation.enabled", value = "false")
  void theOptOutTurnsItOff() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
  }

  /**
   * The pool-specific opt-out holds even when jedis is enabled explicitly.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.jedis.enabled", value = "true")
  @WithConfig(key = "trace.redis-pool-validation.enabled", value = "false")
  void theOptOutWinsOverAnExplicitJedisEnable() {
    assertFalse(new PoolValidationInstrumentation().isEnabled());
  }

  /**
   * Unset, it follows jedis, including when jedis is the only integration enabled.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.jedis.enabled", value = "true")
  void unsetItFollowsAnExplicitJedisEnable() {
    assertTrue(new PoolValidationInstrumentation().isEnabled());
  }
}
