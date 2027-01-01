package datadog.opentracing;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.context.TraceScope;
import io.opentracing.Scope;
import io.opentracing.ScopeManager;
import io.opentracing.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One of the two possible scope managers. See CustomScopeManagerWrapper */
class OTScopeManager implements ScopeManager {
  static final Logger log = LoggerFactory.getLogger(OTScopeManager.class);

  /** Avoid repeated warnings; concurrent calls may log duplicates. */
  private static volatile boolean unsupportedCloseLogged;

  private final TypeConverter converter;
  private final AgentTracer.TracerAPI tracer;

  OTScopeManager(final AgentTracer.TracerAPI tracer, final TypeConverter converter) {
    this.tracer = tracer;
    this.converter = converter;
  }

  @Override
  public Scope activate(final Span span) {
    return activate(span, false);
  }

  @Override
  public Scope activate(final Span span, final boolean finishSpanOnClose) {
    if (null == span) {
      return null;
    }

    final AgentSpan agentSpan = converter.toAgentSpan(span);
    final ContextScope agentScope = tracer.manualAttach(tracer.currentContext().with(agentSpan));

    return converter.toScope(agentScope, finishSpanOnClose);
  }

  /**
   * Returns a view of the active span. With the non-legacy context manager, closing this view does
   * nothing; close the scope returned by {@code activate} to restore the previous context.
   */
  @Deprecated
  @Override
  public Scope active() {
    AgentSpan agentSpan = AgentSpan.fromContext(tracer.currentContext());
    if (null == agentSpan) {
      return null;
    }
    // WARNING... Making an assumption about finishSpanOnClose
    return new OTScope(new FakeScope(agentSpan), false, converter);
  }

  @Override
  public Span activeSpan() {
    return converter.toSpan(AgentSpan.fromContext(tracer.currentContext()));
  }

  static class OTScope implements Scope, TraceScope {
    private final ContextScope delegate;
    private final boolean finishSpanOnClose;
    private final TypeConverter converter;

    OTScope(
        final ContextScope delegate,
        final boolean finishSpanOnClose,
        final TypeConverter converter) {
      this.delegate = delegate;
      this.finishSpanOnClose = finishSpanOnClose;
      this.converter = converter;
    }

    @Override
    public void close() {
      delegate.close();

      if (finishSpanOnClose) {
        AgentSpan.fromScope(delegate).finish();
      }
    }

    @Override
    public Span span() {
      return converter.toSpan(AgentSpan.fromScope(delegate));
    }

    @Override
    public boolean equals(final Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof OTScope)) {
        return false;
      }
      final OTScope otScope = (OTScope) o;
      return AgentSpan.fromScope(delegate).equals(AgentSpan.fromScope(otScope.delegate));
    }

    @Override
    public int hashCode() {
      return AgentSpan.fromScope(delegate).hashCode();
    }

    boolean isFinishSpanOnClose() {
      return finishSpanOnClose;
    }
  }

  private final class FakeScope implements ContextScope {
    private final AgentSpan agentSpan;

    FakeScope(AgentSpan agentSpan) {
      this.agentSpan = agentSpan;
    }

    @Override
    public Context context() {
      return agentSpan;
    }

    @Override
    public void close() {
      if (agentSpan == AgentSpan.fromContext(tracer.currentContext())) {
        if (InstrumenterConfig.get().isLegacyContextManagerEnabled()) {
          tracer.closeActive();
        } else if (!unsupportedCloseLogged) {
          unsupportedCloseLogged = true;
          log.warn(
              "ScopeManager.active().close() has no effect; close the Scope returned by activate() instead");
        }
      } else if (Config.get().isScopeStrictMode()) {
        throw new RuntimeException("Tried to close " + agentSpan + " scope when not on top");
      } else {
        log.warn("Tried to close {} scope when not on top", agentSpan);
      }
    }
  }
}
