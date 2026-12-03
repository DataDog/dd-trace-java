package datadog.trace.bootstrap.instrumentation.decorator;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.SpanPrototype;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import javax.annotation.ParametersAreNonnullByDefault;

@ParametersAreNonnullByDefault
public abstract class ClientDecorator extends BaseDecorator {

  protected abstract String service();

  protected String spanKind() {
    return Tags.SPAN_KIND_CLIENT;
  }

  /**
   * CPA only: whether the integration of this decorator forks the exact remote call task of its
   * calls, so that no bounded one is forked for the same span. See {@link
   * LogicalTasks#forkClientCall}.
   */
  protected boolean forksExactRemoteCall() {
    return false;
  }

  private volatile String boundedCallType;

  private String boundedCallType() {
    String type = boundedCallType;
    if (type == null) {
      boundedCallType = type = LogicalTasks.boundedCallType(component(), service());
    }
    return type;
  }

  @Override
  protected SpanPrototype buildSpanPrototype() {
    // Extend the base prototype with the client-level span.kind. spanKind() is overridable and may
    // read a not-yet-initialized static during singleton construction -- building lazily (via
    // spanPrototype()) preserves the ordering safety the old cached spanKindEntry provided.
    return SpanPrototype.builder()
        .extends_(super.buildSpanPrototype())
        .initKind(spanKind())
        .build();
  }

  @Override
  protected void doAfterStart(final AgentSpan span) {
    final String service = service();
    if (service != null) {
      span.setServiceName(service, component());
    }

    // Generate metrics for all client spans.
    span.setMeasured(true);
    super.doAfterStart(span);
    if (LogicalTasks.CONFIGURED
        && LogicalTasks.hasLiveTraces()
        && !forksExactRemoteCall()
        && Tags.SPAN_KIND_CLIENT.equals(spanKind())) {
      LogicalTasks.forkClientCall(span, boundedCallType());
    }
  }
}
