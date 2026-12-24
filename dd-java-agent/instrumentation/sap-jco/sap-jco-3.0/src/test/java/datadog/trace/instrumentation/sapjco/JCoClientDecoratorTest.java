package datadog.trace.instrumentation.sapjco;

import static datadog.trace.instrumentation.sapjco.JCoClientDecorator.DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class JCoClientDecoratorTest {

  @Test
  void functionNotFoundRecordsSyntheticErrorWithStableType() {
    AgentSpan span = mock(AgentSpan.class);

    DECORATE.onFunctionNotFound(span, "RFC_UNKNOWN_FOO");

    ArgumentCaptor<Throwable> thrown = ArgumentCaptor.forClass(Throwable.class);
    InOrder order = inOrder(span);
    order.verify(span).addThrowable(thrown.capture(), anyByte());
    order.verify(span).setTag("error.type", "function_not_found");

    assertEquals("SAP has no RFC function RFC_UNKNOWN_FOO", thrown.getValue().getMessage());
  }

  @Test
  void functionNotFoundStackStartsAtCaller() {
    AgentSpan span = mock(AgentSpan.class);

    DECORATE.onFunctionNotFound(span, "RFC_UNKNOWN_FOO");

    ArgumentCaptor<Throwable> thrown = ArgumentCaptor.forClass(Throwable.class);
    verify(span).addThrowable(thrown.capture(), anyByte());
    StackTraceElement top = thrown.getValue().getStackTrace()[0];
    assertEquals(getClass().getName(), top.getClassName());
    assertEquals("functionNotFoundStackStartsAtCaller", top.getMethodName());
  }
}
