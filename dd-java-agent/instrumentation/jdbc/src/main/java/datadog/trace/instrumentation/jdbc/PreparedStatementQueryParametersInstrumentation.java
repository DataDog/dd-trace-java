package datadog.trace.instrumentation.jdbc;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.InstrumenterConfig;

/** Captures the values bound to the statements of {@link PreparedStatementInstrumentation}. */
@AutoService(InstrumenterModule.class)
public final class PreparedStatementQueryParametersInstrumentation
    extends AbstractQueryParametersInstrumentation
    implements Instrumenter.ForKnownTypes,
        Instrumenter.ForConfiguredType,
        Instrumenter.HasMethodAdvice {

  public PreparedStatementQueryParametersInstrumentation() {
    super("jdbc");
  }

  @Override
  public String configuredMatchingType() {
    return InstrumenterConfig.get().getJdbcPreparedStatementClassName();
  }

  @Override
  public String[] knownMatchingTypes() {
    return PreparedStatementInstrumentation.CONCRETE_TYPES;
  }
}
