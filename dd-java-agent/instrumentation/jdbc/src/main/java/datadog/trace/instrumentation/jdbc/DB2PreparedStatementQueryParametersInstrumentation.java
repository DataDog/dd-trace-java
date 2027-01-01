package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Captures the values bound to the statements of {@link DB2PreparedStatementInstrumentation}.
 */
@AutoService(InstrumenterModule.class)
public final class DB2PreparedStatementQueryParametersInstrumentation
    extends AbstractQueryParametersInstrumentation
    implements Instrumenter.ForTypeHierarchy,
    Instrumenter.HasMethodAdvice
{
  public DB2PreparedStatementQueryParametersInstrumentation() {
    super("jdbc", "db2");
  }

  @Override
  public String hierarchyMarkerType() {
    return "com.ibm.db2.jcc.DB2PreparedStatement";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }
}
