package datadog.trace.agent.jmxfetch;

import datadog.trace.api.DDSpanTypes;
import datadog.trace.api.interceptor.AbstractTraceInterceptor;
import datadog.trace.api.interceptor.MutableSpan;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import org.datadog.jmxfetch.service.ServiceNameProvider;

public class ServiceNameCollectingTraceInterceptor extends AbstractTraceInterceptor
    implements ServiceNameProvider {

  /*
   * The other span types all set their own service names, so we ignore them. They should not have JVM
   * runtime metrics applied to their service names.
   */
  private static final Set<String> VALID_ENTRY_SPAN_TYPES =
      new HashSet<>(Arrays.asList(DDSpanTypes.HTTP_SERVER, DDSpanTypes.RPC, DDSpanTypes.SOAP));
  private static final AtomicIntegerFieldUpdater<ServiceNameCollectingTraceInterceptor>
      SERVICE_NAMES_SIZE_UPDATER =
          AtomicIntegerFieldUpdater.newUpdater(
              ServiceNameCollectingTraceInterceptor.class, "serviceNamesSize");

  private final int serviceNameLimit;
  private volatile int serviceNamesSize = 0;
  private final ConcurrentHashMap<String, Boolean> serviceNames = new ConcurrentHashMap<>();

  /**
   * Creates an interceptor.
   *
   * @param priority the priority of the interceptor
   * @param serviceNameLimit the largest number of services to collect
   */
  protected ServiceNameCollectingTraceInterceptor(Priority priority, int serviceNameLimit) {
    super(priority);
    this.serviceNameLimit = serviceNameLimit;
  }

  @Override
  public Collection<? extends MutableSpan> onTraceComplete(
      Collection<? extends MutableSpan> trace) {
    if (!trace.isEmpty()) {
      MutableSpan rootSpan = trace.iterator().next().getLocalRootSpan();
      if (VALID_ENTRY_SPAN_TYPES.contains(rootSpan.getSpanType())) {
        // Not a hard limit, the race here is acceptable to not add locking on every trace report
        if (serviceNamesSize < this.serviceNameLimit) {
          if (serviceNames.putIfAbsent(rootSpan.getServiceName(), Boolean.TRUE) == null) {
            SERVICE_NAMES_SIZE_UPDATER.incrementAndGet(this);
          }
        }
      }
    }
    return trace;
  }

  @Override
  public Iterable<String> getServiceNames() {
    return serviceNames.keySet();
  }
}
