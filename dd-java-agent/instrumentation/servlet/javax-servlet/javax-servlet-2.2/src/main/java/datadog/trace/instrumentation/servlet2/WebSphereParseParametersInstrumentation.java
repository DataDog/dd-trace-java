package datadog.trace.instrumentation.servlet2;

import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isProtected;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.appsec.api.blocking.BlockingException;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.instrumentation.servlet.WebSphereBodyParametersHelper;
import javax.servlet.ServletRequest;
import javax.servlet.http.HttpServletRequest;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Marks WebSphere's own POST parameter parsing so the request body wrapping done by {@link
 * ServletRequestBodyInstrumentation} can be skipped while it runs (APPSEC-62022).
 *
 * <p>On traditional WebSphere, {@code SRTServletRequest.parseParameters()} reaches {@code
 * RequestUtils.getPostBody}, which casts {@code getInputStream()} to the container's own {@code
 * com.ibm.ws.webcontainer.srt.http.HttpInputStream}. Returning our wrapper there causes a {@code
 * ClassCastException}. Shares the "servlet-request-body" name with {@link
 * ServletRequestBodyInstrumentation} so both are disabled together.
 */
@AutoService(InstrumenterModule.class)
public class WebSphereParseParametersInstrumentation extends InstrumenterModule.AppSec
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {
  public WebSphereParseParametersInstrumentation() {
    super("servlet-request-body");
  }

  @Override
  public String muzzleDirective() {
    return "servlet-2.x-and-3.0.x";
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    // Same scope as ServletRequestBodyInstrumentation
    return not(hasClassNamed("javax.servlet.ReadListener"));
  }

  @Override
  public String[] knownMatchingTypes() {
    // SRTServletRequest31 is only shipped with Servlet 3.1+, which this module never applies to
    return new String[] {"com.ibm.ws.webcontainer.srt.SRTServletRequest"};
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("parseParameters").and(takesNoArguments()).and(isPublic().or(isProtected())),
        WebSphereParseParametersInstrumentation.class.getName() + "$ParseParametersAdvice");
  }

  /**
   * Not gated by a request context: the marker is cheap and keeping it unconditional guarantees
   * that every increment is matched by a decrement.
   */
  static class ParseParametersAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void before() {
      CallDepthThreadLocalMap.incrementCallDepth(ServletRequest.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    static void after(
        @Advice.This final HttpServletRequest req, @Advice.Thrown(readOnly = false) Throwable t) {
      if (CallDepthThreadLocalMap.decrementCallDepth(ServletRequest.class) > 0 || t != null) {
        return;
      }
      // the body was read without the AppSec wrapper: publish the parsed body parameters instead
      if (WebSphereBodyParametersHelper.publishBodyParameters(req)) {
        t = new BlockingException("Blocked request (for SRTServletRequest/parseParameters)");
      }
    }
  }
}
