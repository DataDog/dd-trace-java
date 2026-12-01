package datadog.trace.instrumentation.opentracing31;

import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.DDSpan;
import datadog.trace.instrumentation.opentracing.DefaultLogHandler;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import datadog.trace.test.util.DDJavaSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
abstract class ScopeManagerCloseTest extends DDJavaSpecification {
  CoreTracer tracer;
  private AgentTracer.TracerAPI previousTracer;
  private ContextHandle previousContext;
  DDSpan parent;
  DDSpan child;
  OTScopeManager manager;
  TypeConverter converter;

  @BeforeEach
  void setUpContext() {
    previousTracer = AgentTracer.get();
    tracer = CoreTracer.builder().writer(new ListWriter()).build();
    AgentTracer.forceRegister(tracer);
    previousContext = Context.current().checkpoint();
    parent = (DDSpan) tracer.startSpan("test", "parent");
    parent.swap();
    Context.setCaptureEnabled(false);
    child = (DDSpan) tracer.startSpan("test", "child");
    converter = new TypeConverter(new DefaultLogHandler());
    manager = new OTScopeManager(tracer, converter);
  }

  @AfterEach
  void restoreContext() {
    previousContext.swap();
    child.finish();
    parent.finish();
    tracer.close();
    AgentTracer.forceRegister(previousTracer);
  }
}
