package datadog.trace.instrumentation.openai_java;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import java.util.Arrays;
import java.util.List;

@AutoService(InstrumenterModule.class)
public class ChatCompletionModule extends InstrumenterModule.Tracing {
  public ChatCompletionModule() {
    super("openai-java");
  }

  /**
   * Validate this module only against the full openai-java SDK. The slim openai-java-responses
   * artifact does not contain the classes this module needs.
   */
  @Override
  public String muzzleDirective() {
    return "openai-java";
  }

  @Override
  public List<Instrumenter> typeInstrumentations() {
    return Arrays.asList(
        new ChatCompletionServiceAsyncInstrumentation(),
        new ChatCompletionServiceInstrumentation());
  }
}
