package datadog.trace.agent.tooling.async;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Suppresses context capture while a library schedules internal background work.
 */
public abstract class AsyncPropagationSuppressingInstrumentation
    extends InstrumenterModule.ContextTracking implements Instrumenter.HasMethodAdvice
{
  protected AsyncPropagationSuppressingInstrumentation() {
    super("java_concurrent");
  }

  /**
   * Selects methods within the types matched by this instrumentation.
   */
  protected abstract ElementMatcher<? super MethodDescription> suppressedMethods();

  @Override
  public final void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(suppressedMethods(), SuppressAsyncPropagationAdvice.class.getName());
  }

  @Override
  public final String muzzleDirective() {
    return "async-propagation-suppression";
  }
}
