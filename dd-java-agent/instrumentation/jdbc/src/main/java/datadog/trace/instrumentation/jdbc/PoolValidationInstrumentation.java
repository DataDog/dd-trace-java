package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.blackholeSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.BlackHoleSpan;
import net.bytebuddy.asm.Advice;

/**
 * Stops connection pools' liveness checks from producing spans.
 *
 * <p>A pool checks that a connection is still usable by running a validation query, such as {@code
 * SELECT 1 FROM DUAL}, or by calling {@link java.sql.Connection#isValid}. Those checks run on
 * borrow, on return, and from keepalive timers, so they show up both inside application traces and
 * as standalone root spans. The advice runs each check under a black-hole span: nothing it executes
 * creates a span or injects trace context into the database.
 *
 * <p>Statements the pool runs on the application's behalf, such as connection init SQL, stay
 * traced. So does validation through an application-supplied validator (a c3p0 {@code
 * ConnectionTester} that isn't one of c3p0's own, including a subclass of its default): it runs
 * application code, and the black-hole span would also hide the request context that SQL RASP
 * checks need. Tomcat JDBC is handled by {@link TomcatPoolValidationInstrumentation}, which needs
 * Tomcat's types.
 *
 * <p>On by default with the {@code jdbc} integration; {@code
 * DD_TRACE_JDBC_POOL_REPORT_VALIDATION_SPANS=true} restores the checks' spans.
 */
@AutoService(InstrumenterModule.class)
public final class PoolValidationInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  private static final String HIKARI_POOL_BASE = "com.zaxxer.hikari.pool.PoolBase";
  private static final String HIKARI_POOL_ELF = "com.zaxxer.hikari.pool.PoolElf";
  private static final String DBCP2_CONNECTION = "org.apache.commons.dbcp2.PoolableConnection";
  private static final String TOMCAT_DBCP2_CONNECTION =
      "org.apache.tomcat.dbcp.dbcp2.PoolableConnection";
  private static final String C3P0_POOL_MANAGER =
      "com.mchange.v2.c3p0.impl.C3P0PooledConnectionPool$1PooledConnectionResourcePoolManager";

  public PoolValidationInstrumentation() {
    super("jdbc");
  }

  /**
   * Whether to mute pools' liveness checks: yes unless {@code
   * DD_TRACE_JDBC_POOL_REPORT_VALIDATION_SPANS=true}, which restores their spans, for example while
   * investigating slow validation. Muting also needs the {@code jdbc} integration.
   */
  static boolean poolValidationEnabled() {
    return !InstrumenterConfig.get().isJdbcPoolReportValidationSpans();
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && poolValidationEnabled();
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      HIKARI_POOL_BASE, // HikariCP 2.4.1+
      HIKARI_POOL_ELF, // HikariCP 2.4.0
      DBCP2_CONNECTION, // standalone
      TOMCAT_DBCP2_CONNECTION, // bundled with Tomcat
      C3P0_POOL_MANAGER
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String muteAdvice = PoolValidationInstrumentation.class.getName() + "$MuteValidationAdvice";
    // isConnectionAlive (isConnectionDead in 7.x) runs on borrow and from the keepalive timer;
    // checkValidationSupport runs the test query once when a connection is created
    transformer.applyAdvice(
        namedOneOf("isConnectionAlive", "isConnectionDead", "checkValidationSupport")
            .and(isDeclaredBy(namedOneOf(HIKARI_POOL_BASE, HIKARI_POOL_ELF))),
        muteAdvice);
    transformer.applyAdvice(
        named("validate").and(isDeclaredBy(namedOneOf(DBCP2_CONNECTION, TOMCAT_DBCP2_CONNECTION))),
        muteAdvice);
    transformer.applyAdvice(
        named("testPooledConnection").and(isDeclaredBy(named(C3P0_POOL_MANAGER))),
        PoolValidationInstrumentation.class.getName() + "$C3p0ValidationAdvice");
  }

  public static final class MuteValidationAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter() {
      // a forwarding overload, or an outer mute, already silences this thread
      final Context parentContext = currentContext();
      if (spanFromContext(parentContext) instanceof BlackHoleSpan) {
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

  /**
   * c3p0 runs an application-supplied {@code ConnectionTester} here too; that stays traced. Only
   * c3p0's own checks are muted: its own testers, and, on 0.10+ where no tester is set by default,
   * its built-in check. Its {@code connectionTesterIsDefault} flag is an {@code instanceof}, so
   * it's also true for an application subclass of the default tester; the class name is checked
   * instead.
   */
  public static final class C3p0ValidationAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        // typed as Object so the advice carries no reference to c3p0's types
        @Advice.FieldValue("val$connectionTester") final Object tester) {
      // no tester (c3p0 0.10+'s default) means c3p0's built-in check: a Connection.isValid call or
      // its preferredTestQuery
      if (tester != null && !tester.getClass().getName().startsWith("com.mchange.v2.c3p0.")) {
        return null;
      }
      final Context parentContext = currentContext();
      if (spanFromContext(parentContext) instanceof BlackHoleSpan) {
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
