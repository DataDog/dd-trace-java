package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameEndsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameStartsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentSpan;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Records the values bound to the prepared statements of {@link
 * AbstractPreparedStatementInstrumentation}, and puts them on the span of each execution. Installed
 * only when the capture is on, so that otherwise the driver setters keep their size and statements
 * get no {@link QueryParameters} field.
 */
public abstract class AbstractQueryParametersInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForBootstrap, Instrumenter.HasMethodAdvice {

  public AbstractQueryParametersInstrumentation(
      String instrumentationName, String... additionalNames) {
    super(instrumentationName, additionalNames);
  }

  @Override
  public boolean isEnabled() {
    // Like CodeOriginInstrumentation, rather than defaultEnabled(): enabling the jdbc integration
    // explicitly must not turn the capture on.
    return super.isEnabled() && InstrumenterConfig.get().isCaptureQueryParameters();
  }

  @Override
  public int order() {
    // Applied after the modules starting the execution spans, so that ExecuteAdvice runs inside
    // PreparedStatementAdvice: the span is active on enter, and not finished yet on exit.
    return 1;
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap("java.sql.PreparedStatement", QueryParameters.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // values are not captured for batches, which run several sets of values.
    // StatementQueryParametersInstrumentation forgets them after a batch, and on close, which
    // drivers declare on their Statement class
    transformer.applyAdvice(
        nameStartsWith("execute")
            .and(not(nameEndsWith("Batch")))
            .and(takesArguments(0))
            .and(isPublic()),
        AbstractQueryParametersInstrumentation.class.getName() + "$ExecuteAdvice");
    // Advice take `@Advice.This Statement`: some instrumented types declare the setters without
    // implementing PreparedStatement (Postgres `AbstractJdbc4Statement`), which ByteBuddy rejects.
    // index for PreparedStatement, name for CallableStatement
    ElementMatcher.Junction<MethodDescription> parameterSetter =
        isPublic().and(takesArgument(0, int.class).or(takesArgument(0, String.class)));
    transformer.applyAdvice(
        parameterSetter.and(
            // the setters whose second argument is the bound value
            namedOneOf(
                    "setArray",
                    "setAsciiStream",
                    "setBigDecimal",
                    "setBinaryStream",
                    "setBlob",
                    "setBoolean",
                    "setByte",
                    "setBytes",
                    "setCharacterStream",
                    "setClob",
                    "setDate",
                    "setDouble",
                    "setFloat",
                    "setInt",
                    "setLong",
                    "setNCharacterStream",
                    "setNClob",
                    "setNString",
                    "setRef",
                    "setRowId",
                    "setShort",
                    "setSQLXML",
                    "setString",
                    "setTime",
                    "setTimestamp",
                    "setUnicodeStream",
                    "setURL")
                .and(takesArguments(2).or(takesArguments(3)))
                .or(named("setObject").and(takesArguments(2)))),
        AbstractQueryParametersInstrumentation.class.getName() + "$SetParameterAdvice");
    transformer.applyAdvice(
        parameterSetter
            .and(named("setObject"))
            .and(takesArguments(3).or(takesArguments(4)))
            .and(takesArgument(2, int.class).or(takesArgument(2, named("java.sql.SQLType")))),
        AbstractQueryParametersInstrumentation.class.getName() + "$SetObjectWithSqlTypeAdvice");
    transformer.applyAdvice(
        parameterSetter.and(named("setNull")).and(takesArgument(1, int.class)),
        AbstractQueryParametersInstrumentation.class.getName() + "$SetNullAdvice");
    transformer.applyAdvice(
        parameterSetter.and(named("registerOutParameter")),
        AbstractQueryParametersInstrumentation.class.getName() + "$RegisterOutParameterAdvice");
    transformer.applyAdvice(
        isPublic().and(named("clearParameters")).and(takesArguments(0)),
        AbstractQueryParametersInstrumentation.class.getName() + "$ClearParametersAdvice");
  }

  public static class ExecuteAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.This final Statement statement) {
      // only the outermost execution has a span, started by PreparedStatementAdvice unless it
      // couldn't trace the statement, in which case the active span belongs to the caller
      if (1 != CallDepthThreadLocalMap.getCallDepth(Statement.class)
          || !(statement instanceof PreparedStatement)) {
        return;
      }
      final AgentSpan span = currentSpan();
      if (null == span || !JDBCDecorator.isPreparedStatementSpan(span)) {
        return;
      }
      final QueryParameters queryParameters =
          InstrumentationContext.get(PreparedStatement.class, QueryParameters.class)
              .get((PreparedStatement) statement);
      if (null != queryParameters) {
        queryParameters.applyTo(span);
      }
    }

    /** An execution may replace the values of INOUT parameters, without calling a setter. */
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.This final Statement statement) {
      if (statement instanceof PreparedStatement) {
        final QueryParameters queryParameters =
            InstrumentationContext.get(PreparedStatement.class, QueryParameters.class)
                .get((PreparedStatement) statement);
        if (null != queryParameters && queryParameters.hasOutParameters()) {
          queryParameters.invalidate();
        }
      }
    }
  }

  /**
   * Records the values on exit, once the driver accepted them. Only the outermost setter records,
   * since drivers may implement a setter with another one, for example a named setter with the
   * positional one.
   */
  public static class SetParameterAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static int onEnter() {
      return CallDepthThreadLocalMap.incrementCallDepth(QueryParameters.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.Enter final int depth,
        @Advice.This final Statement statement,
        @Advice.Argument(value = 0, typing = Assigner.Typing.DYNAMIC) final Object key,
        @Advice.Argument(value = 1, typing = Assigner.Typing.DYNAMIC) final Object value,
        @Advice.Origin("#m") final String setter,
        @Advice.Thrown final Throwable throwable) {
      CallDepthThreadLocalMap.decrementCallDepth(QueryParameters.class);
      if (depth > 0 || null != throwable || !(statement instanceof PreparedStatement)) {
        return;
      }
      QueryParameters.getOrCreate(
              InstrumentationContext.get(PreparedStatement.class, QueryParameters.class),
              (PreparedStatement) statement)
          .bind(key, setter, value);
    }
  }

  public static class SetObjectWithSqlTypeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static int onEnter() {
      return CallDepthThreadLocalMap.incrementCallDepth(QueryParameters.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.Enter final int depth,
        @Advice.This final Statement statement,
        @Advice.Argument(value = 0, typing = Assigner.Typing.DYNAMIC) final Object key,
        @Advice.Argument(1) final Object value,
        @Advice.Argument(value = 2, typing = Assigner.Typing.DYNAMIC) final Object sqlType,
        @Advice.Thrown final Throwable throwable) {
      CallDepthThreadLocalMap.decrementCallDepth(QueryParameters.class);
      if (depth > 0 || null != throwable || !(statement instanceof PreparedStatement)) {
        return;
      }
      QueryParameters.getOrCreate(
              InstrumentationContext.get(PreparedStatement.class, QueryParameters.class),
              (PreparedStatement) statement)
          .bindWithSqlType(key, value, sqlType);
    }
  }

  public static class SetNullAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static int onEnter() {
      return CallDepthThreadLocalMap.incrementCallDepth(QueryParameters.class);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
        @Advice.Enter final int depth,
        @Advice.This final Statement statement,
        @Advice.Argument(value = 0, typing = Assigner.Typing.DYNAMIC) final Object key,
        @Advice.Argument(1) final int sqlType,
        @Advice.Thrown final Throwable throwable) {
      CallDepthThreadLocalMap.decrementCallDepth(QueryParameters.class);
      if (depth > 0 || null != throwable || !(statement instanceof PreparedStatement)) {
        return;
      }
      QueryParameters.getOrCreate(
              InstrumentationContext.get(PreparedStatement.class, QueryParameters.class),
              (PreparedStatement) statement)
          .bindNull(key, sqlType);
    }
  }

  public static class RegisterOutParameterAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(@Advice.This final Statement statement) {
      if (statement instanceof PreparedStatement) {
        QueryParameters.getOrCreate(
                InstrumentationContext.get(PreparedStatement.class, QueryParameters.class),
                (PreparedStatement) statement)
            .registerOutParameter();
      }
    }
  }

  public static class ClearParametersAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(@Advice.This final Statement statement) {
      if (!(statement instanceof PreparedStatement)) {
        return;
      }
      final QueryParameters queryParameters =
          InstrumentationContext.get(PreparedStatement.class, QueryParameters.class)
              .get((PreparedStatement) statement);
      if (null != queryParameters) {
        queryParameters.clear();
      }
    }
  }
}
