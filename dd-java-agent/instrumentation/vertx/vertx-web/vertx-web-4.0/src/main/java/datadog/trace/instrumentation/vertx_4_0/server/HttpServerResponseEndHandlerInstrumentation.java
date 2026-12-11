package datadog.trace.instrumentation.vertx_4_0.server;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.muzzle.Reference;

@AutoService(InstrumenterModule.class)
public class HttpServerResponseEndHandlerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes,
    Instrumenter.HasMethodAdvice
{
  public HttpServerResponseEndHandlerInstrumentation() {
    super("vertx", "vertx-4.0");
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {VertxVersionMatcher.HTTP_1X_SERVER_RESPONSE};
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
  public String[] knownMatchingTypes() {
    return new String[] {
        "io.vertx.core.http.impl.Http1xServerResponse",
        "io.vertx.core.http.impl.Http2ServerResponse",
        "io.vertx.core.http.impl.http1.Http1ServerResponse", // HTTP/1 response when v >= 5.1
        "io.vertx.core.http.impl.HttpServerResponseImpl" // HTTP/2 response when v >= 5.1
    };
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
