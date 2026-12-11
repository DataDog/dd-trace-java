package datadog.trace.instrumentation.vertx_3_4.server;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;

@AutoService(InstrumenterModule.class)
public class HttpServerResponseEndHandlerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public HttpServerResponseEndHandlerInstrumentation() {
    super("vertx", "vertx-3.4");
  }

  /**
   * Claims the normalized route classes of vertx-web-common as helpers: {@code EndHandlerWrapper}
   * reaches them through {@code RouteHandlerWrapper}, and they are outside this module's compiled
   * output, so the build-time helper discovery would skip them otherwise.
   */
  @Override
  public boolean isHelperClass(String className) {
    return className.startsWith("datadog.trace.instrumentation.vertx_web.");
  }

  @Override
  public String instrumentedType() {
    return "io.vertx.core.http.impl.HttpServerResponseImpl";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
          .and(named("endHandler"))
          .and(isPublic())
          .and(takesArgument(0, named("io.vertx.core.Handler"))),
        packageName + ".EndHandlerWrapperAdvice"
    );
  }
}
