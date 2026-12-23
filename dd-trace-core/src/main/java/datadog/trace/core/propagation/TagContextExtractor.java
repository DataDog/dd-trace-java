package datadog.trace.core.propagation;

import datadog.trace.api.TraceConfig;
import datadog.trace.api.TracePropagationStyle;
import datadog.trace.api.metrics.ContextExtractionMetrics;
import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import java.util.function.Supplier;

public class TagContextExtractor implements HttpCodec.Extractor {
  private static final ContextExtractionMetrics METRICS = ContextExtractionMetrics.getInstance();

  private final Supplier<TraceConfig> traceConfigSupplier;
  private final ThreadLocal<ContextInterpreter> ctxInterpreter;

  public TagContextExtractor(
      final Supplier<TraceConfig> traceConfigSupplier, final ContextInterpreter.Factory factory) {
    this.traceConfigSupplier = traceConfigSupplier;
    this.ctxInterpreter = ThreadLocal.withInitial(factory::create);
  }

  @Override
  public <C> TagContext extract(final C carrier, final AgentPropagation.ContextVisitor<C> getter) {
    ContextInterpreter interpreter = interpret(carrier, getter);
    TagContext context = interpreter.build();
    recordOutcome(interpreter, context instanceof ExtractedContext);
    return context;
  }

  /** This thread's interpreter, as the last {@link #interpret} left it. */
  protected final ContextInterpreter interpreter() {
    return this.ctxInterpreter.get();
  }

  /** Runs this thread's interpreter over the carrier, ready to build. */
  protected final <C> ContextInterpreter interpret(
      final C carrier, final AgentPropagation.ContextVisitor<C> getter) {
    ContextInterpreter interpreter = this.ctxInterpreter.get().reset(traceConfigSupplier.get());
    getter.forEachKey(carrier, interpreter);
    return interpreter;
  }

  /**
   * Counts what this extraction yielded for the interpreter's style: a context, a header that was
   * present but invalid, or no header at all. Styles that are not measured are skipped.
   */
  protected final void recordOutcome(ContextInterpreter interpreter, boolean extracted) {
    TracePropagationStyle style = interpreter.style();
    if (!ContextExtractionMetrics.isMeasured(style)) {
      return;
    }
    if (extracted) {
      METRICS.onExtracted(style);
    } else if (interpreter.headerPresent()) {
      METRICS.onMalformed(style);
    } else {
      METRICS.onMissing(style);
    }
  }

  @Override
  public void cleanup() {
    ctxInterpreter.remove();
  }
}
