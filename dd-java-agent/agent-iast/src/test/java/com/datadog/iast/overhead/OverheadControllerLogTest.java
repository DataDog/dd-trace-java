package com.datadog.iast.overhead;

import static com.datadog.iast.overhead.Operations.REPORT_VULNERABILITY;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.IastSystem;
import com.datadog.iast.overhead.OverheadController.OverheadControllerDebugAdapter;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

class OverheadControllerLogTest extends DDJavaSpecification {

  private boolean defaultDebug;
  private Logger defaultLogger;

  @BeforeEach
  void setup() {
    defaultDebug = IastSystem.DEBUG;
    defaultLogger = OverheadControllerDebugAdapter.LOGGER;
    IastSystem.DEBUG = true;
  }

  @AfterEach
  void cleanup() {
    IastSystem.DEBUG = defaultDebug;
    OverheadControllerDebugAdapter.LOGGER = defaultLogger;
  }

  @Test
  void onAcquireRequest() {
    // given:
    Logger logger = mockLogger();
    OverheadController controller = OverheadController.build(Config.get(), null);
    when(logger.isDebugEnabled()).thenReturn(true);

    // when:
    assertDoesNotThrow(controller::acquireRequest);

    // then:
    verify(logger).isDebugEnabled();
    verify(logger).debug(anyString(), any(), any(), any());
    verifyNoMoreInteractions(logger);

    // when:
    clearInvocations(logger);
    when(logger.isDebugEnabled()).thenReturn(false);
    assertDoesNotThrow(controller::acquireRequest);

    // then:
    verify(logger).isDebugEnabled();
    verifyNoMoreInteractions(logger);
  }

  @Test
  void onResetRequest() {
    // given:
    Logger logger = mockLogger();
    OverheadController controller = OverheadController.build(Config.get(), null);
    when(logger.isDebugEnabled()).thenReturn(true);

    // when:
    assertDoesNotThrow(controller::releaseRequest);

    // then:
    verify(logger).isDebugEnabled();
    verify(logger).debug(anyString(), any(), any());
    verifyNoMoreInteractions(logger);

    // when:
    clearInvocations(logger);
    when(logger.isDebugEnabled()).thenReturn(false);
    assertDoesNotThrow(controller::releaseRequest);

    // then:
    verify(logger).isDebugEnabled();
    verifyNoMoreInteractions(logger);
  }

  @Test
  void onHasQuota() {
    // given:
    OverheadController controller = OverheadController.build(Config.get(), null);

    // when / then:
    assertDoesNotThrow(() -> controller.hasQuota(REPORT_VULNERABILITY, mock(AgentSpan.class)));

    // when / then:
    assertDoesNotThrow(() -> controller.hasQuota(REPORT_VULNERABILITY, null));
  }

  @Test
  void onConsumeQuota() {
    // given:
    OverheadController controller = OverheadController.build(Config.get(), null);

    // when / then:
    assertDoesNotThrow(() -> controller.consumeQuota(REPORT_VULNERABILITY, mock(AgentSpan.class)));

    // when / then:
    assertDoesNotThrow(() -> controller.consumeQuota(REPORT_VULNERABILITY, null));
  }

  @Test
  void onReset() {
    // given:
    OverheadController controller = OverheadController.build(Config.get(), null);

    // when / then:
    assertDoesNotThrow(controller::reset);
  }

  private static Logger mockLogger() {
    Logger logger = mock(Logger.class);
    OverheadControllerDebugAdapter.LOGGER = logger;
    return logger;
  }
}
