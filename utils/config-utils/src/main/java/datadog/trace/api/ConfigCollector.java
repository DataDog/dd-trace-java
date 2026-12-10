package datadog.trace.api;

import static datadog.config.ConfigOrigin.DEFAULT;
import static datadog.config.ConfigOrigin.REMOTE;
import static datadog.trace.api.ConfigSetting.ABSENT_SEQ_ID;
import static datadog.trace.api.ConfigSetting.DEFAULT_SEQ_ID;
import static datadog.trace.api.ConfigSetting.HIDDEN_VALUE;

import datadog.config.ConfigOrigin;
import datadog.config.ConfigReporter;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.function.Function;
import javax.annotation.Nullable;

/**
 * Collects system properties and environment variables set by the user and used by the tracer. Puts
 * to this map will happen in Config and ConfigProvider classes, which can run concurrently with
 * consumers. So this is based on a ConcurrentHashMap to deal with it.
 *
 * <p>Settings are keyed by their canonical name, so the same setting reported under its property
 * name and its environment variable name is collected once per origin.
 */
public class ConfigCollector implements ConfigReporter {
  private static final ConfigCollector INSTANCE = new ConfigCollector();

  private ConfigCollector() {}

  private static final AtomicReferenceFieldUpdater<ConfigCollector, Map> COLLECTED_UPDATER =
      AtomicReferenceFieldUpdater.newUpdater(ConfigCollector.class, Map.class, "collected");

  private static final Function<ConfigOrigin, Map<String, ConfigSetting>> NEW_SUB_MAP =
      k -> new ConcurrentHashMap<>();

  private volatile Map<ConfigOrigin, Map<String, ConfigSetting>> collected =
      new ConcurrentHashMap<>();

  public static ConfigCollector get() {
    return INSTANCE;
  }

  public void put(String key, Object value, ConfigOrigin origin, int seqId) {
    put(key, value, origin, seqId, null);
  }

  public void put(String key, Object value, ConfigOrigin origin, int seqId, String configId) {
    ConfigSetting setting = ConfigSetting.of(key, value, origin, seqId, configId);
    Map<String, ConfigSetting> configMap = collected.computeIfAbsent(origin, NEW_SUB_MAP);
    configMap.put(setting.key, setting); // replaces any previous value for this key at origin
  }

  /**
   * Reports the default of a setting. It does not replace a previous default of the setting, unless
   * the previous default is null and this one is not.
   *
   * @param key the setting name
   * @param value the default value
   */
  public void putDefault(String key, Object value) {
    ConfigSetting setting = ConfigSetting.of(key, value, DEFAULT, DEFAULT_SEQ_ID);
    Map<String, ConfigSetting> configMap = collected.computeIfAbsent(DEFAULT, NEW_SUB_MAP);
    configMap.merge(
        setting.key,
        setting,
        (previous, current) ->
            previous.value == null && current.value != null ? current : previous);
  }

  /**
   * {@inheritDoc}
   *
   * <p>A default reported with the default sequence id does not replace a previous default of the
   * key. A default reported with a higher sequence id, as the value in use when no configured value
   * is valid, replaces it. A sensitive value is hidden.
   */
  @Override
  public void report(
      String name,
      @Nullable Object value,
      ConfigOrigin origin,
      int seqId,
      @Nullable String configId,
      boolean sensitive) {
    Object reported = sensitive && value != null ? HIDDEN_VALUE : value;
    if (origin == DEFAULT && seqId == DEFAULT_SEQ_ID) {
      putDefault(name, reported);
    } else {
      put(name, reported, origin, seqId, configId);
    }
  }

  /**
   * Report single configuration setting with REMOTE origin.
   *
   * @param key configuration key to report
   * @param value configuration value to report
   */
  public void putRemote(String key, Object value) {
    put(key, value, REMOTE, ABSENT_SEQ_ID);
  }

  /**
   * Report multiple configuration settings with REMOTE origin.
   *
   * @param configMap map of configuration key-value pairs to report
   */
  public void putRemote(Map<String, Object> configMap) {
    // attempt merge+replace to avoid collector seeing partial update
    Map<String, ConfigSetting> merged = new ConcurrentHashMap<>();

    // prepare update
    for (Map.Entry<String, Object> entry : configMap.entrySet()) {
      ConfigSetting setting =
          ConfigSetting.of(entry.getKey(), entry.getValue(), REMOTE, ABSENT_SEQ_ID);
      merged.put(setting.key, setting);
    }
    Set<String> updatedKeys = new HashSet<>(merged.keySet());

    while (true) {
      // first try adding our update to the map
      Map<String, ConfigSetting> current = collected.putIfAbsent(REMOTE, merged);
      if (current == null) {
        break; // success, no merging required
      }
      // merge existing entries with updated entries
      current.forEach(merged::putIfAbsent);
      if (collected.replace(REMOTE, current, merged)) {
        break; // success, atomically swapped in merged map
      }
      // roll back to original update before next attempt
      merged.keySet().retainAll(updatedKeys);
    }
  }

  @SuppressWarnings("unchecked")
  public Map<ConfigOrigin, Map<String, ConfigSetting>> collect() {
    if (!collected.isEmpty()) {
      return COLLECTED_UPDATER.getAndSet(this, new ConcurrentHashMap<>());
    } else {
      return Collections.emptyMap();
    }
  }
}
