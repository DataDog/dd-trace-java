/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package datadog.trace.instrumentation.logback;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.any;
import static net.bytebuddy.matcher.ElementMatchers.isBootstrapClassLoader;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class LogbackLoggerInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public LogbackLoggerInstrumentation() {
    super("logback", "logs-intake", "logs-intake-logback");
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    // Helpers cannot be injected into the bootstrap class loader, where instrumentation tests load
    // Logback
    return Config.get().isLogPatternInject()
            && !isLogsIntakeEnabled()
        ? any()
        : not(isBootstrapClassLoader());
  }

  @Override
  public String instrumentedType() {
    return "ch.qos.logback.classic.Logger";
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "ch.qos.logback.classic.spi.ILoggingEvent", AgentSpanContext.class.getName());
  }

  @Override
  public String[] helperClassNames() {
    // Opt-in bootstrap Logback cannot receive app-classloader helpers. This helper is
    // referenced only by the logs-intake advice, which is disabled in this case.
    return Config.get().isLogPatternInject()
            && !isLogsIntakeEnabled()
        ? new String[0]
        : new String[] {packageName + ".LogsIntakeHelper"};
  }

  private static boolean isLogsIntakeEnabled() {
    InstrumenterConfig config = InstrumenterConfig.get();
    return config.isAppLogsCollectionEnabled()
        || (config.isTraceEnabled() && config.isAgentlessLogSubmissionEnabled());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(named("callAppenders"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("ch.qos.logback.classic.spi.ILoggingEvent"))),
        LogbackLoggerInstrumentation.class.getName() + "$CallAppendersAdvice");
    if (isLogsIntakeEnabled()) {
      transformer.applyAdvice(
          isMethod()
              .and(isPublic())
              .and(named("callAppenders"))
              .and(takesArguments(1))
              .and(takesArgument(0, named("ch.qos.logback.classic.spi.ILoggingEvent"))),
          LogbackLoggerInstrumentation.class.getName() + "$LogsIntakeAdvice");
    }
  }

  public static class CallAppendersAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(0) ILoggingEvent event) {
      if (event == null) {
        return;
      }
      AgentSpan span = activeSpan();

      if (span != null && traceConfig(span).isLogsInjectionEnabled()) {
        InstrumentationContext.get(ILoggingEvent.class, AgentSpanContext.class)
            .put(event, span.spanContext());
      }
    }
  }

  public static class LogsIntakeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(0) ILoggingEvent event) {
      if (event != null) {
        LogsIntakeHelper.log(event);
      }
    }
  }
}
