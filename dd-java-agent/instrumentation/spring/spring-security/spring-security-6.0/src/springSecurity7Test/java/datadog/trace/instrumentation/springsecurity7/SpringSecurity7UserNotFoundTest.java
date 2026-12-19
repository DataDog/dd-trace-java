package datadog.trace.instrumentation.springsecurity7;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.appsec.AppSecEventTracker;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.core.DDSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Checks that login failures on Spring Security 7, where user details services create {@code
 * UsernameNotFoundException} through the {@code fromUsername} factory, report whether the user
 * exists.
 */
@WithConfig(key = "appsec.enabled", value = "true")
@WithConfig(key = "remote_config.enabled", value = "false")
@WithConfig(key = "appsec.auto-user-instrumentation-mode", value = "identification")
class SpringSecurity7UserNotFoundTest extends AbstractInstrumentationTest {

  private static boolean appSecWasActive;

  @BeforeAll
  static void activateAppSec() {
    appSecWasActive = ActiveSubsystems.APPSEC_ACTIVE;
    ActiveSubsystems.APPSEC_ACTIVE = true;
    AppSecEventTracker.install();
  }

  @AfterAll
  static void restoreAppSec() {
    ActiveSubsystems.APPSEC_ACTIVE = appSecWasActive;
  }

  @Test
  void failedLoginWithNonExistingUser() throws Exception {
    DDSpan span = login("not_existing_user", "some_password");

    assertEquals("not_existing_user", span.getTag("appsec.events.users.login.failure.usr.login"));
    assertEquals(true, span.getTag("appsec.events.users.login.failure.track"));
    assertEquals(false, span.getTag("appsec.events.users.login.failure.usr.exists"));
  }

  @Test
  void failedLoginWithExistingUserButWrongPassword() throws Exception {
    DDSpan span = login("admin", "wrong_password");

    assertEquals("admin", span.getTag("appsec.events.users.login.failure.usr.login"));
    assertEquals(true, span.getTag("appsec.events.users.login.failure.track"));
    // Existing users are not reported: only user not found is detected
    assertNull(span.getTag("appsec.events.users.login.failure.usr.exists"));
  }

  private static DDSpan login(String username, String password) throws Exception {
    AgentSpan span = startSpan("test", "login");
    try (ContextScope scope = activateSpan(span)) {
      assertTrue(SpringSecurity7Logins.failsToLogin(username, password), "login failure");
    } finally {
      span.finish();
    }
    writer.waitForTraces(1);
    return writer.firstTrace().get(0);
  }
}
