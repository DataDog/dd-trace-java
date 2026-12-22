package com.datadog.iast.model;

import static com.datadog.iast.model.ModelTestHelper.span;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.Test;

class LocationTest extends DDJavaSpecification {

  private static final long SPAN_ID = 123456;

  @Test
  void forStack() {
    // given:
    AgentSpan span = span(SPAN_ID);
    StackTraceElement stack = new StackTraceElement("declaringClass", "methodName", "fileName", 42);

    // when:
    Location location = Location.forSpanAndStack(span, stack);

    // then:
    assertEquals(SPAN_ID, location.getSpanId());
    assertEquals("declaringClass", location.getPath());
    assertEquals(42, location.getLine());
    assertEquals(stack.getMethodName(), location.getMethod());
  }

  @Test
  void forSpanAndClassAndMethod() {
    // given:
    AgentSpan span = span(SPAN_ID);
    String declaringClass = "declaringClass";
    String methodName = "methodName";

    // when:
    Location location = Location.forSpanAndClassAndMethod(span, declaringClass, methodName);

    // then:
    assertEquals(SPAN_ID, location.getSpanId());
    assertEquals("declaringClass", location.getPath());
    assertEquals(-1, location.getLine());
    assertEquals(methodName, location.getMethod());
  }

  @Test
  void forClassAndMethodAndLine() {
    // given:
    String declaringClass = "declaringClass";
    String methodName = "methodName";
    int line = 42;

    // when:
    Location location = Location.forClassAndMethodAndLine(declaringClass, methodName, line);

    // then:
    assertEquals("declaringClass", location.getPath());
    assertEquals(line, location.getLine());
    assertEquals(methodName, location.getMethod());
  }
}
