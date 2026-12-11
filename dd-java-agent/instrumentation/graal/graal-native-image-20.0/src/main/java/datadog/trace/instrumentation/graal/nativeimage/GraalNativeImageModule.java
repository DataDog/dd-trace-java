package datadog.trace.instrumentation.graal.nativeimage;

import static java.util.Arrays.asList;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.List;

@AutoService(InstrumenterModule.class)
public class GraalNativeImageModule extends AbstractNativeImageModule {

  @Override
  public String[] muzzleIgnoredClassNames() {
    // JVMCI classes which are part of GraalVM but aren't available in public repositories
    return new String[] {
      "jdk.vm.ci.meta.ResolvedJavaType", "jdk.vm.ci.meta.ResolvedJavaField",
    };
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(
        new AnnotationSubstitutionProcessorInstrumentation(),
        new LinkAtBuildTimeInstrumentation(),
        new NativeImageGeneratorRunnerInstrumentation(),
        new ResourcesFeatureInstrumentation());
  }
}
