package datadog.trace.instrumentation.vertx_4_0.core;

import static net.bytebuddy.matcher.ElementMatchers.none;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** Instruments query parameter decoding shared by the Vert.x 5.1 request implementations. */
@AutoService(InstrumenterModule.class)
public final class HttpServerRequestBaseInstrumentation
    extends AbstractHttpServerRequestInstrumentation implements Instrumenter.ForSingleType {

  @Override
  public String instrumentedType() {
    return "io.vertx.core.http.impl.HttpServerRequestBase";
  }

  @Override
  protected ElementMatcher.Junction<MethodDescription> attributesFilter() {
    return none();
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // params() delegates to params(boolean).
    instrumentParams(transformer, takesArguments(boolean.class));
  }
}
