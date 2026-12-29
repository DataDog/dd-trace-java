package datadog.trace.instrumentation.springsecurity5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.ActiveSubsystems;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;

@AutoService(InstrumenterModule.class)
public class AuthenticationManagerInstrumentation extends InstrumenterModule.AppSec
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public AuthenticationManagerInstrumentation() {
    super("spring-security");
  }

  @Override
  public String hierarchyMarkerType() {
    return "org.springframework.security.authentication.AuthenticationManager";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("authenticate"))
            .and(takesArgument(0, named("org.springframework.security.core.Authentication")))
            .and(returns(named("org.springframework.security.core.Authentication")))
            .and(isPublic()),
        getClass().getName() + "$AuthenticationManagerAdvice");
  }

  /**
   * Only the outermost call is reported: a {@code ProviderManager} delegates to its parent (the
   * default Spring Boot wiring), so one login would otherwise be handled once per level.
   */
  public static class AuthenticationManagerAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static int onEnter() {
      return CallDepthThreadLocalMap.incrementCallDepth(AuthenticationManager.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.Enter final int depth,
        @Advice.Argument(0) final Authentication authentication,
        @Advice.Return final Authentication result,
        @Advice.Thrown final Throwable throwable) {
      if (depth > 0) {
        return;
      }
      CallDepthThreadLocalMap.reset(AuthenticationManager.class);
      if (throwable != null && !(throwable instanceof AuthenticationException)) {
        return;
      }
      if (ActiveSubsystems.APPSEC_ACTIVE) {
        SpringSecurityUserEventDecorator.DECORATE.onLogin(
            authentication, (AuthenticationException) throwable, result);
      }
    }
  }
}
