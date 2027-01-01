package datadog.trace.instrumentation.pekkohttp;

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
public final class PekkoHttpRouteModule extends InstrumenterModule.Tracing {
  public PekkoHttpRouteModule() {
    super("pekko-http-route");
  }

  @Override
  protected boolean defaultEnabled() {
    return super.defaultEnabled() && InstrumenterConfig.get().isTraceOtelSemanticsEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("org.apache.pekko.http.scaladsl.server.PathMatcher", "java.lang.String");
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(
        new PekkoHttpPathMatcherInstrumentation(), new PekkoHttpDirectiveInstrumentation());
  }
}
