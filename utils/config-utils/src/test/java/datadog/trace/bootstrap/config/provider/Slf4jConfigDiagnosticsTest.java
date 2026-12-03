package datadog.trace.bootstrap.config.provider;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class Slf4jConfigDiagnosticsTest {
  private final Logger logger = (Logger) LoggerFactory.getLogger(Slf4jConfigDiagnostics.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Slf4jConfigDiagnostics diagnostics = new Slf4jConfigDiagnostics();
  private Level level;

  @BeforeEach
  void captureLogs() {
    this.level = this.logger.getLevel();
    this.logger.setLevel(Level.DEBUG);
    this.logs.start();
    this.logger.addAppender(this.logs);
  }

  @AfterEach
  void releaseLogs() {
    this.logger.detachAppender(this.logs);
    this.logger.setLevel(this.level);
  }

  @Test
  void warnsAboutInvalidValues() {
    IllegalArgumentException cause = new IllegalArgumentException("Not a number");

    this.diagnostics.invalidValue("DD_TRACE_RATE_LIMIT", "many", ENV, cause, false);
    this.diagnostics.invalidValue("DD_TRACE_ENABLED", "yes", JVM_PROP, null, false);

    assertLog(0, Level.WARN, "Invalid configuration for DD_TRACE_RATE_LIMIT from env_var: 'many'");
    assertEquals("Not a number", this.logs.list.get(0).getThrowableProxy().getMessage());
    assertLog(1, Level.WARN, "Invalid configuration for DD_TRACE_ENABLED from jvm_prop: 'yes'");
    assertNull(this.logs.list.get(1).getThrowableProxy());
  }

  @Test
  void hidesInvalidSensitiveValues() {
    NumberFormatException cause = new NumberFormatException("For input string: \"secret\"");

    this.diagnostics.invalidValue("DD_API_KEY", "secret", ENV, cause, true);

    assertLog(0, Level.WARN, "Invalid configuration for DD_API_KEY from env_var: '<hidden>'");
    assertNull(this.logs.list.get(0).getThrowableProxy());
  }

  @Test
  void logsAmbiguousSpellingsAtDebugLevel() {
    this.diagnostics.ambiguousSpelling(
        "DD_TRACE_ENABLED", JVM_PROP, "dd.trace-enabled", "dd.trace.enabled");

    assertLog(
        0,
        Level.DEBUG,
        "Both dd.trace-enabled and dd.trace.enabled set DD_TRACE_ENABLED from jvm_prop,"
            + " ignoring dd.trace.enabled");
  }

  @Test
  void logsUndeclaredFamilyMembersAtDebugLevel() {
    this.diagnostics.undeclaredFamilyMember("DD_TRACE_{name}_ENABLED", "DD_TRACE_UNKNOWN_ENABLED");

    assertLog(
        0,
        Level.DEBUG,
        "DD_TRACE_UNKNOWN_ENABLED is not a declared member of DD_TRACE_{name}_ENABLED");
  }

  @Test
  void warnsAboutIgnoredBuildTimeOverrides() {
    this.diagnostics.ignoredBuildTimeOverride("DD_TRACE_KAFKA_ENABLED", true, false, false);
    this.diagnostics.ignoredBuildTimeOverride("DD_API_KEY", "built", "live", true);

    assertLog(
        0,
        Level.WARN,
        "DD_TRACE_KAFKA_ENABLED=false ignored: build-time setting, the native image was built with"
            + " true");
    assertLog(
        1,
        Level.WARN,
        "DD_API_KEY=<hidden> ignored: build-time setting, the native image was built with"
            + " <hidden>");
  }

  private void assertLog(int index, Level level, String message) {
    ILoggingEvent event = this.logs.list.get(index);
    assertEquals(level, event.getLevel());
    assertEquals(message, event.getFormattedMessage());
  }
}
