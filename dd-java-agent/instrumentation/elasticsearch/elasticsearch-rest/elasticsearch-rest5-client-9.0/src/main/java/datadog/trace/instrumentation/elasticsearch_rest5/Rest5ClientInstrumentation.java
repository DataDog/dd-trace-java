package datadog.trace.instrumentation.elasticsearch_rest5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;

/**
 * Instruments the Elasticsearch Java client's low-level {@code Rest5Client}, which is built on
 * Apache HttpClient 5 and replaces {@code RestClient} as the transport of Elasticsearch Java client
 * 9 (used by Spring Boot 4).
 */
@AutoService(InstrumenterModule.class)
public class Rest5ClientInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  private static final String REST5_PACKAGE = "co.elastic.clients.transport.rest5_client.low_level";

  public Rest5ClientInstrumentation() {
    super("elasticsearch", "elasticsearch-rest", "elasticsearch-rest5");
  }

  @Override
  public String instrumentedType() {
    return REST5_PACKAGE + ".Rest5Client";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(named("performRequest"))
            .and(takesArguments(1))
            .and(takesArgument(0, named(REST5_PACKAGE + ".Request"))),
        packageName + ".Rest5ClientAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(isPublic())
            .and(named("performRequestAsync"))
            .and(takesArguments(2))
            .and(takesArgument(0, named(REST5_PACKAGE + ".Request")))
            .and(takesArgument(1, named(REST5_PACKAGE + ".ResponseListener"))),
        packageName + ".Rest5ClientAdvice");
  }
}
