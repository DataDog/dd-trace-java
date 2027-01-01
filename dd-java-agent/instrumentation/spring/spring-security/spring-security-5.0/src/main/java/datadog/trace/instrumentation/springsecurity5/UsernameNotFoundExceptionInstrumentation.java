package datadog.trace.instrumentation.springsecurity5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class UsernameNotFoundExceptionInstrumentation extends InstrumenterModule.AppSec
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public UsernameNotFoundExceptionInstrumentation() {
    super("spring-security");
  }

  @Override
  public String hierarchyMarkerType() {
    return "org.springframework.security.core.userdetails.UsernameNotFoundException";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return extendsClass(named(hierarchyMarkerType()));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor().and(takesArgument(0, named("java.lang.String"))).and(isPublic()),
        getClass().getName() + "$UsernameNotFoundExceptionAdvice");
    // Spring Security 7 user details services throw UsernameNotFoundException.fromUsername(...),
    // which calls a private constructor not matched above
    transformer.applyAdvice(
        isMethod()
            .and(isStatic())
            .and(named("fromUsername"))
            .and(takesArgument(0, named("java.lang.String"))),
        getClass().getName() + "$UsernameNotFoundExceptionAdvice");
  }

  public static class UsernameNotFoundExceptionAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter() {
      SpringSecurityUserEventDecorator.DECORATE.onUserNotFound();
    }
  }
}
