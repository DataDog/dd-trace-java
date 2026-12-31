package datadog.trace.instrumentation.scalatest;

import static java.util.Arrays.asList;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.List;

/**
 * Groups the ScalaTest reporter instrumentations.
 */
@AutoService(InstrumenterModule.class)
public final class ScalatestReporterModule extends InstrumenterModule.CiVisibility {
  public ScalatestReporterModule() {
    super("ci-visibility", "scalatest");
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(new DispatchReporterInstrumentation(), new SortingReporterInstrumentation());
  }
}
