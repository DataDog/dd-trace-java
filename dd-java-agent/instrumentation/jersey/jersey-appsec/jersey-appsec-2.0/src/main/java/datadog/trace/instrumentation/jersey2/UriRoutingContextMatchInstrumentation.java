package datadog.trace.instrumentation.jersey2;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.appsec.route.NormalizedRouteHelper;
import net.bytebuddy.asm.Advice;
import org.glassfish.jersey.server.internal.routing.UriRoutingContext;
import org.glassfish.jersey.server.model.ResourceMethod;

/**
 * Captures the base URI, the bound path parameters and the handling method once Jersey (2 and 3)
 * has matched the resource method, for {@code _dd.appsec.normalized_route}. The helper reads the
 * {@code encodedTemplateValues} field rather than calling {@code getPathParameters}, which {@link
 * UriRoutingContextInstrumentation} hooks to run the WAF.
 */
@AutoService(InstrumenterModule.class)
public class UriRoutingContextMatchInstrumentation extends InstrumenterModule.AppSec
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public UriRoutingContextMatchInstrumentation() {
    super("jersey");
  }

  @Override
  public String muzzleDirective() {
    return "jersey_server_2+3";
  }

  @Override
  public String instrumentedType() {
    return "org.glassfish.jersey.server.internal.routing.UriRoutingContext";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("setMatchedResourceMethod").and(takesArguments(1)),
        getClass().getName() + "$SetMatchedResourceMethodAdvice"
    );
  }

  public static class SetMatchedResourceMethodAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    static void after(
        @Advice.This final UriRoutingContext thiz,
        @Advice.Argument(0) final ResourceMethod resourceMethod
    ) {
      if (!NormalizedRouteHelper.isEnabled()) {
        return;
      }
      // the helper reads the private field encodedTemplateValues reflectively (getPathParameters
      // runs the WAF): an @Advice.FieldValue would fail the whole transformation of this type if a
      // Jersey version dropped the field, since muzzle does not validate field names
      // the handling method ties the match to the dispatched resource method, so a resource method
      // called directly by another one does not reuse it
      JaxRsRequestMatchCapture.capture(thiz, thiz.getBaseUri(), resourceMethod);
    }
  }
}
