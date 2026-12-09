package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.InstrumentationContext;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Forgets the values recorded by {@link AbstractQueryParametersInstrumentation} after batches and
 * on close, which drivers declare on their Statement class rather than on their prepared statement
 * classes. Installed only when the capture is on.
 */
@AutoService(InstrumenterModule.class)
public final class StatementQueryParametersInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForBootstrap,
        Instrumenter.ForTypeHierarchy,
        Instrumenter.HasMethodAdvice {

  public StatementQueryParametersInstrumentation() {
    super("jdbc");
  }

  @Override
  public boolean isEnabled() {
    // see AbstractQueryParametersInstrumentation
    return super.isEnabled() && InstrumenterConfig.get().isJdbcCaptureQueryParameters();
  }

  @Override
  public String hierarchyMarkerType() {
    return null; // bootstrap type
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named("java.sql.Statement"));
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("java.sql.PreparedStatement", QueryParameters.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isPublic().and(namedOneOf("executeBatch", "executeLargeBatch")).and(takesArguments(0)),
        StatementQueryParametersInstrumentation.class.getName()
            + "$InvalidateQueryParametersAdvice");
    transformer.applyAdvice(
        isPublic().and(named("close")).and(takesArguments(0)),
        StatementQueryParametersInstrumentation.class.getName() + "$ForgetQueryParametersAdvice");
  }

  /** Drivers may replace the bound values while running a batch, without calling a setter. */
  public static class InvalidateQueryParametersAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.This final Statement statement) {
      if (!(statement instanceof PreparedStatement)) {
        return;
      }
      final QueryParameters queryParameters =
          InstrumentationContext.get(PreparedStatement.class, QueryParameters.class)
              .get((PreparedStatement) statement);
      if (null != queryParameters) {
        queryParameters.invalidate();
      }
    }
  }

  /**
   * Drops the values of a closed statement, which may stay reachable for long, for example in a
   * statement cache.
   */
  public static class ForgetQueryParametersAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.This final Statement statement) {
      if (statement instanceof PreparedStatement) {
        InstrumentationContext.get(PreparedStatement.class, QueryParameters.class)
            .remove((PreparedStatement) statement);
      }
    }
  }
}
