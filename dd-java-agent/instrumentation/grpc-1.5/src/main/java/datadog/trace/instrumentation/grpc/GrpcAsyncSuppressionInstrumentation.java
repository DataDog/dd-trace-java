package datadog.trace.instrumentation.grpc;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameEndsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class GrpcAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation
    implements Instrumenter.CanShortcutTypeMatching {

  private static final String SERVER_TRANSPORT_LISTENER =
      "io.grpc.internal.ServerImpl$ServerTransportListenerImpl";
  private static final ElementMatcher<TypeDescription> MANAGED_CHANNEL =
      nameEndsWith("io.grpc.internal.ManagedChannelImpl");

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {SERVER_TRANSPORT_LISTENER};
  }

  @Override
  public boolean onlyMatchKnownTypes() {
    return false;
  }

  @Override
  public String hierarchyMarkerType() {
    return null;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return MANAGED_CHANNEL;
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("init")
        .and(isDeclaredBy(named(SERVER_TRANSPORT_LISTENER)))
        .or(named("rescheduleIdleTimer").and(isDeclaredBy(MANAGED_CHANNEL)));
  }
}
