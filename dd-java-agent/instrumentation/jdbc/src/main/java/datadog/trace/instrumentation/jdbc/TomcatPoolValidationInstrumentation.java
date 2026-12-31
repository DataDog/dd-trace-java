package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.blackholeSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.instrumentation.api.BlackHoleSpan;
import net.bytebuddy.asm.Advice;
import org.apache.tomcat.jdbc.pool.PoolConfiguration;
import org.apache.tomcat.jdbc.pool.PooledConnection;

/**
 * Stops Tomcat JDBC's liveness checks from producing spans, as {@link
 * PoolValidationInstrumentation} does for the other pools.
 *
 * <p>Its own module because the advice reads Tomcat's pool configuration, so muzzle can skip it
 * where Tomcat JDBC is absent without disabling the other pools.
 *
 * <p>Stays traced: an application-supplied {@code Validator}, which Tomcat runs in place of the
 * validation query (application code, whose SQL RASP checks need the request context); and
 * connection init SQL, which Tomcat runs through {@code validate(VALIDATE_INIT)} when it's set.
 * Without init SQL, {@code VALIDATE_INIT} (test-on-connect) runs the validation query and is muted
 * like any other check. When Tomcat is going to skip the check (its test is off for this action, or
 * the last validation is within the validation interval), nothing is muted, so the common borrow
 * and return path stays free.
 */
@AutoService(InstrumenterModule.class)
public final class TomcatPoolValidationInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public TomcatPoolValidationInstrumentation() {
    super("jdbc");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && PoolValidationInstrumentation.poolValidationEnabled();
  }

  @Override
  public String instrumentedType() {
    return "org.apache.tomcat.jdbc.pool.PooledConnection";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // validate(int) forwards here, so matching only this overload mutes each check once
    transformer.applyAdvice(
        named("validate")
            .and(takesArguments(2))
            .and(takesArgument(0, int.class))
            .and(takesArgument(1, String.class)),
        TomcatPoolValidationInstrumentation.class.getName() + "$ValidateAdvice");
  }

  public static final class ValidateAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        @Advice.This final PooledConnection connection,
        @Advice.Argument(0) final int validateAction) {
      PoolConfiguration pool = connection.getPoolProperties();
      if (pool.getValidator() != null
          || (validateAction == PooledConnection.VALIDATE_INIT && pool.getInitSQL() != null)) {
        return null;
      }
      final Context parentContext = currentContext();
      if (spanFromContext(parentContext) instanceof BlackHoleSpan) {
        return null;
      }
      // Tomcat calls this on every borrow and return, and returns early when the action's test is
      // off or the last validation is recent; skip the mute then, so the fast path pays nothing.
      // This mirrors Tomcat's own checks: a mismatch only mutes a check that didn't run, or
      // leaves one traced as before.
      boolean testing;
      switch (validateAction) {
        case PooledConnection.VALIDATE_BORROW:
          testing = pool.isTestOnBorrow();
          break;
        case PooledConnection.VALIDATE_RETURN:
          testing = pool.isTestOnReturn();
          break;
        case PooledConnection.VALIDATE_IDLE:
          testing = pool.isTestWhileIdle();
          break;
        case PooledConnection.VALIDATE_INIT:
          testing = pool.isTestOnConnect();
          break;
        default:
          testing = true;
      }
      if (!testing || connection.isDiscarded()) {
        return null;
      }
      long interval = pool.getValidationInterval();
      if (validateAction != PooledConnection.VALIDATE_INIT
          && interval > 0
          && System.currentTimeMillis() - connection.getLastValidated() < interval) {
        return null;
      }
      return parentContext.with(blackholeSpan()).attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter final ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }
}
