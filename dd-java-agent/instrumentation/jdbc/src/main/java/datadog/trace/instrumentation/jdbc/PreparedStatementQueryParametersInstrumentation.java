package datadog.trace.instrumentation.jdbc;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;

/**
 * Captures the values bound to the statements of {@link PreparedStatementInstrumentation}.
 */
@AutoService(InstrumenterModule.class)
public final class PreparedStatementQueryParametersInstrumentation
    extends AbstractQueryParametersInstrumentation
    implements Instrumenter.ForKnownTypes,
    Instrumenter.ForConfiguredType,
    Instrumenter.HasMethodAdvice
{
  /**
   * The base classes where MariaDB Connector/J declares the setters, {@code clearParameters},
   * {@code registerOutParameter} and batches. They are only known types here: the span module would
   * otherwise also start spans for the batch methods these classes declare, with the default
   * config.
   */
  private static final String[] MARIADB_BASE_TYPES = {
      // v2.x, which declares the setters on BasePrepareStatement
      "org.mariadb.jdbc.BasePrepareStatement",
      // v1.x and v2.x callable bases, which declare registerOutParameter
      "org.mariadb.jdbc.CallableProcedureStatement",
      "org.mariadb.jdbc.CallableFunctionStatement",
      // v3.x, which declares the setters and batches on BasePreparedStatement
      "org.mariadb.jdbc.BasePreparedStatement",
      // v3.x callables, which declare clearParameters and registerOutParameter
      "org.mariadb.jdbc.BaseCallableStatement",
      "org.mariadb.jdbc.FunctionStatement"
  };
  private static final String[] KNOWN_TYPES =
      concat(PreparedStatementInstrumentation.CONCRETE_TYPES, MARIADB_BASE_TYPES);

  public PreparedStatementQueryParametersInstrumentation() {
    super("jdbc");
  }

  @Override
  public String configuredMatchingType() {
    return InstrumenterConfig.get().getJdbcPreparedStatementClassName();
  }

  @Override
  public String[] knownMatchingTypes() {
    return KNOWN_TYPES;
  }

  private static String[] concat(String[] first, String[] second) {
    final String[] types = new String[first.length + second.length];
    System.arraycopy(first, 0, types, 0, first.length);
    System.arraycopy(second, 0, types, first.length, second.length);
    return types;
  }
}
