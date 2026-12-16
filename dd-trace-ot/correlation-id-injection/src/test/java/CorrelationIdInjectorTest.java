import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.opentracing.DDTracer;
import datadog.trace.api.CorrelationIdentifier;
import datadog.trace.api.GlobalTracer;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import io.opentracing.Scope;
import io.opentracing.Span;
import java.lang.reflect.Field;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
abstract class CorrelationIdInjectorTest extends DDJavaSpecification {

  @BeforeEach
  void resetInjectorRegistrationForFreshManager() throws ReflectiveOperationException {
    Class<?> injectorType =
        Class.forName("datadog.trace.correlation.CorrelationIdInjectors$InjectorType");
    Field registered = injectorType.getDeclaredField("registered");
    registered.setAccessible(true);
    for (Object type : injectorType.getEnumConstants()) {
      registered.setBoolean(type, false);
    }
  }

  protected static final String LOG_PATTERN =
      "TRACE_ID=%X{"
          + CorrelationIdentifier.getTraceIdKey()
          + "} SPAN_ID=%X{"
          + CorrelationIdentifier.getSpanIdKey()
          + "} %m";

  @Test
  void testCorrelationIdInjection() throws Exception {
    DDTracer tracer = buildTracer();
    LogJournal journal = buildJournal();
    TestLogger logger = buildLogger();

    logger.log("Event without context");

    assertEquals("TRACE_ID= SPAN_ID= Event without context", journal.nextLog());

    Span rootSpan = tracer.buildSpan("operation1").start();
    Scope rootScope = tracer.activateSpan(rootSpan);
    logger.log("Event with root span context");

    assertEquals(expectedLog("Event with root span context"), journal.nextLog());

    Span childSpan = tracer.buildSpan("operation1").asChildOf(rootSpan).start();
    Scope childScope = tracer.activateSpan(childSpan);
    logger.log("Event with child span context");

    assertEquals(expectedLog("Event with child span context"), journal.nextLog());

    childScope.close();
    childSpan.finish();
    logger.log("Event with root span context");

    assertEquals(expectedLog("Event with root span context"), journal.nextLog());

    rootScope.close();
    rootSpan.finish();
    logger.log("Event without context");

    assertEquals("TRACE_ID= SPAN_ID= Event without context", journal.nextLog());

    tracer.close();
  }

  private static String expectedLog(String message) {
    return String.format(
        "TRACE_ID=%s SPAN_ID=%s %s",
        CorrelationIdentifier.getTraceId(), CorrelationIdentifier.getSpanId(), message);
  }

  DDTracer buildTracer() {
    DDTracer tracer = new DDTracer.DDTracerBuilder().build();
    GlobalTracer.registerIfAbsent(tracer);
    return tracer;
  }

  abstract LogJournal buildJournal();

  abstract TestLogger buildLogger();

  interface LogJournal {
    String nextLog();
  }

  interface TestLogger {
    void log(String message);
  }
}
