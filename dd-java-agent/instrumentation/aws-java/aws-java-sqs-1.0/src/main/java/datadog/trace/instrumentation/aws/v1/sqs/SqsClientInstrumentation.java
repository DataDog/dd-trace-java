package datadog.trace.instrumentation.aws.v1.sqs;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import com.amazonaws.handlers.RequestHandler2;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;

/**
 * AWS SDK v1 instrumentation
 */
@AutoService(InstrumenterModule.class)
public final class SqsClientInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  private static final String INSTRUMENTATION_NAME = "aws-sdk";

  public SqsClientInstrumentation() {
    super(INSTRUMENTATION_NAME);
  }

  @Override
  public String instrumentedType() {
    return "com.amazonaws.handlers.HandlerChainFactory";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("newRequestHandler2Chain")),
        SqsClientInstrumentation.class.getName() + "$HandlerChainAdvice"
    );
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(
        "com.amazonaws.AmazonWebServiceRequest",
        "datadog.context.Context"
    );
  }

  public static class HandlerChainAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void addHandler(@Advice.Return final List<RequestHandler2> handlers) {
      // Startup config covers clients built before the tracer (and its live config) is installed
      if (Config.get().isDataStreamsEnabled()
          || traceConfig().isDataStreamsEnabled()
          || Config.get().isSqsInjectDatadogAttributeEnabled()) {
        for (RequestHandler2 interceptor : handlers) {
          if (interceptor instanceof SqsInterceptor) {
            // list already has our interceptor, return to builder
            return;
          }
        }
        handlers.add(
            new SqsInterceptor(InstrumentationContext.get(
                "com.amazonaws.AmazonWebServiceRequest",
                "datadog.context.Context"
            ))
        );
      }
    }
  }
}
