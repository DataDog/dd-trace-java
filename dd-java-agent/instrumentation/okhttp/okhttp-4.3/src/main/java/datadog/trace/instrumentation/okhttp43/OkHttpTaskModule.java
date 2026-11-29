package datadog.trace.instrumentation.okhttp43;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs each task of OkHttp's TaskRunner for the coverage owner of the code that scheduled it, as
 * the executor integrations do for the tasks they hand over, and the runner's loop between tasks
 * for Shared. The executor integrations exclude the loop, which runs the tasks of every queue, so
 * without this module its code and its tasks belong to whatever test the loop thread's context is
 * in.
 */
@AutoService(InstrumenterModule.class)
public final class OkHttpTaskModule extends InstrumenterModule.CiVisibility {

  static final String TASK_CLASS_NAME = "okhttp3.internal.concurrent.Task";

  public OkHttpTaskModule() {
    super("ci-visibility", "okhttp", "okhttp-4");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().isCiVisibilityCoverageLineProbesEnabled();
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(TASK_CLASS_NAME, AtomicReference.class.getName());
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {packageName + ".TaskOwners", packageName + ".TaskOwners$NewSlot"};
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return asList(
        new TaskQueueInstrumentation(),
        new TaskInstrumentation(),
        new TaskRunnerLoopInstrumentation());
  }
}
