package datadog.trace.instrumentation.jbosslogmanager;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.log.AgentlessLogSubmission;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.MDC;

@AutoService(InstrumenterModule.class)
public class LoggerNodeInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public LoggerNodeInstrumentation() {
    super("jboss-logmanager");
  }

  @Override
  public String instrumentedType() {
    return "org.jboss.logmanager.LoggerNode";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("org.jboss.logmanager.ExtLogRecord", AgentSpanContext.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("publish")).and(
            takesArgument(0, named("org.jboss.logmanager.ExtLogRecord"))
        ),
        LoggerNodeInstrumentation.class.getName() + "$AttachContextAdvice"
    );
    if (InstrumenterConfig.get().isAgentlessLogSubmissionEnabled()) {
      transformer.applyAdvice(
          isMethod().and(named("publish")).and(
              takesArgument(0, named("org.jboss.logmanager.ExtLogRecord"))
          ),
          LoggerNodeInstrumentation.class.getName() + "$SubmitLogAdvice"
      );
    }
  }

  public static class AttachContextAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean attachContext(@Advice.Argument(0) ExtLogRecord record) {
      final int callDepth = CallDepthThreadLocalMap.incrementCallDepth(ExtLogRecord.class);
      if (callDepth > 0) {
        return false;
      }

      AgentSpan span = activeSpan();

      if (span != null && traceConfig(span).isLogsInjectionEnabled()) {
        InstrumentationContext
          .get(ExtLogRecord.class, AgentSpanContext.class)
          .put(record, span.spanContext());
      }

      return true;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void resetDepth(@Advice.Enter boolean shouldReset) {
      if (shouldReset) {
        CallDepthThreadLocalMap.reset(ExtLogRecord.class);
      }
    }
  }

  public static class SubmitLogAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static boolean submit(@Advice.Argument(0) ExtLogRecord record) {
      if (CallDepthThreadLocalMap.incrementCallDepth(AgentlessLogSubmission.class) > 0) {
        return false;
      }
      try {
        String level = AgentlessLogSubmission.julLevel(record.getLevel().intValue());
        if (AgentlessLogSubmission.isLevelEnabled(level)) {
          AgentlessLogSubmission.submit(
              record.getThreadName(),
              level,
              record.getLoggerName(),
              record.getFormattedMessage(),
              record.getThrown(),
              record.getMillis(),
              MDC.copy()
          );
        }
      } catch (Throwable ignored) {
      }
      return true;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void resetDepth(@Advice.Enter boolean shouldReset) {
      if (shouldReset) {
        CallDepthThreadLocalMap.reset(AgentlessLogSubmission.class);
      }
    }
  }
}
