package datadog.trace.instrumentation.servlet5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.returns;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletRequest;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Registers {@link FinishAsyncListener} when a request whose span {@link
 * WebLogicServletInstrumentation} created enters async mode. Registering at {@code startAsync}
 * rather than when the servlet returns keeps the span open across a {@code dispatch()} called
 * before the return, when {@code isAsyncStarted()} already reports {@code false}.
 */
@AutoService(InstrumenterModule.class)
public class WebLogicAsyncInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {
  public WebLogicAsyncInstrumentation() {
    super("servlet", "servlet-5");
  }

  /** Same reason as {@link WebLogicServletInstrumentation#muzzleDirective()}. */
  @Override
  public String muzzleDirective() {
    return "weblogic";
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    return hasClassNamed("weblogic.servlet.internal.WebAppServletContext");
  }

  @Override
  public String hierarchyMarkerType() {
    return "jakarta.servlet.ServletRequest";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("startAsync"))
            .and(isPublic())
            .and(returns(named("jakarta.servlet.AsyncContext"))),
        getClass().getName() + "$StartAsyncAdvice");
  }

  public static class StartAsyncAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after(
        @Advice.This final ServletRequest request, @Advice.Return final AsyncContext context) {
      if (context != null) {
        FinishAsyncListener.register(request, context);
      }
    }
  }
}
