package datadog.trace.instrumentation.redisson30;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Which settings turn Redisson keepalive muting on and off. The module itself needs {@code
 * redisson}; this switch only decides whether the keepalive advice is applied. Forked: it rebuilds
 * the global config.
 */
// registered for the class, so the original config is saved before the first test, whether or
// not that test carries a @WithConfig
@ExtendWith(WithConfigExtension.class)
class PoolValidationEnablementForkedTest {
  @Test
  void onByDefault() {
    assertTrue(RedissonInstrumentation.poolValidationEnabled());
  }

  @Test
  @WithConfig(key = "trace.redis-pool-validation.enabled", value = "false")
  void theOptOutTurnsItOff() {
    assertFalse(RedissonInstrumentation.poolValidationEnabled());
  }

  /**
   * The opt-out holds even when redisson is the only integration enabled.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.redisson.enabled", value = "true")
  @WithConfig(key = "trace.redis-pool-validation.enabled", value = "false")
  void theOptOutWinsOverAnExplicitRedissonEnable() {
    assertFalse(RedissonInstrumentation.poolValidationEnabled());
  }

  /**
   * Unset, it stays on when redisson is the only integration enabled.
   */
  @Test
  @WithConfig(key = "integrations.enabled", value = "false")
  @WithConfig(key = "trace.redisson.enabled", value = "true")
  void unsetItFollowsAnExplicitRedissonEnable() {
    assertTrue(RedissonInstrumentation.poolValidationEnabled());
  }
}
