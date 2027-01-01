package datadog.trace.instrumentation.akkahttp;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import java.util.List;
import java.util.Map;

/** Captures matched routes and selects their completed directive branches. */
@AutoService(InstrumenterModule.class)
public final class AkkaHttpRouteModule extends InstrumenterModule.Tracing {
  public AkkaHttpRouteModule() {
    super("akka-http-route");
  }

  @Override
  protected boolean defaultEnabled() {
    return super.defaultEnabled() && InstrumenterConfig.get().isTraceOtelSemanticsEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("akka.http.scaladsl.server.PathMatcher", "java.lang.String");
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(new AkkaHttpPathMatcherInstrumentation(), new AkkaHttpDirectiveInstrumentation());
  }
}
