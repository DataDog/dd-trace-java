package datadog.trace.api.remoteconfig;

import static datadog.trace.api.remoteconfig.RemoteConfigConfig.REMOTE_CONFIG_CONFIG_DESC;
import static datadog.trace.api.telemetry.LogCollector.SEND_TELEMETRY;

import datadog.trace.api.Config;
import datadog.trace.api.GlobalConfig;
import datadog.trace.api.internal.VisibleForTesting;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ServiceNameCollector {

  private static final Logger log = LoggerFactory.getLogger(ServiceNameCollector.class);

  private static final Object LOCK = new Object();
  @Nullable private static volatile ServiceNameCollector instance;

  public static ServiceNameCollector get() {
    ServiceNameCollector collector = instance;
    if (collector == null) {
      synchronized (LOCK) {
        collector = instance;
        if (collector == null) {
          collector = new ServiceNameCollector(GlobalConfig.load(REMOTE_CONFIG_CONFIG_DESC));
          instance = collector;
        }
      }
    }
    return collector;
  }

  private final int maxExtraServices;
  private final ConcurrentHashMap<String, String> services;

  volatile boolean limitReachedLogged = false;

  private ServiceNameCollector(RemoteConfigConfig remoteConfig) {
    this.maxExtraServices = remoteConfig.maxExtraServices();
    this.services = new ConcurrentHashMap<>(this.maxExtraServices);
  }

  @VisibleForTesting
  static ServiceNameCollector newServiceNameCollector(RemoteConfigConfig remoteConfig) {
    return new ServiceNameCollector(remoteConfig);
  }

  public void addService(final String serviceName) {
    if (serviceName == null || serviceName.isEmpty()) {
      return;
    }
    if (services.size() >= this.maxExtraServices) {
      if (!limitReachedLogged) {
        log.debug(
            SEND_TELEMETRY,
            "extra service limit({}) reached: service {} can't be added",
            this.maxExtraServices,
            serviceName);
        limitReachedLogged = true;
      }
      return;
    }
    services.putIfAbsent(serviceName, serviceName);
  }

  /**
   * Get the list of unique services deduplicated by case. There is no locking on the addService map
   * so, the method is not thread safe.
   *
   * @return the list of unique services, or {@code null} if none have been collected
   */
  @Nullable
  public List<String> getServices() {
    if (services.isEmpty()) {
      return null;
    }
    final Set<String> uniqueNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    uniqueNames.addAll(services.keySet());
    uniqueNames.remove(Config.get().getServiceName());
    return uniqueNames.isEmpty() ? null : new ArrayList<>(uniqueNames);
  }

  public void clear() {
    services.clear();
  }

  @VisibleForTesting
  static void setInstance(ServiceNameCollector collector) {
    instance = collector;
  }
}
