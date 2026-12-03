package datadog.config;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.JVM_PROP;
import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ConfigInternals.family;
import static datadog.config.internal.ConfigInternals.freeze;
import static datadog.config.internal.ConfigInternals.resolve;
import static datadog.config.internal.TestSources.source;
import static java.util.Arrays.asList;
import static java.util.Collections.newSetFromMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.internal.ConfigResolver;
import datadog.config.internal.Conversion;
import datadog.config.internal.FamilySpec;
import datadog.config.internal.KeySpec;
import datadog.config.source.ConfigSource;
import datadog.config.test.RecordingConfigReporter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FrozenConfigTest {
  private static final KeySpec<Boolean> KAFKA =
      KeySpec.builder("DD_TRACE_KAFKA_ENABLED", Conversion.BOOLEAN)
          .defaultValue(true)
          .lifecycle(BUILD_TIME)
          .build();
  private static final KeySpec<String> EXCLUDES =
      KeySpec.builder("DD_TRACE_CLASSES_EXCLUDE", Conversion.STRING)
          .lifecycle(BUILD_TIME)
          .aliases("DD_TRACE_CLASSES_EXCLUDED")
          .build();
  private static final FamilySpec<Boolean> INTEGRATIONS =
      FamilySpec.builder("DD_TRACE_{name}_ENABLED", Conversion.BOOLEAN)
          .member("DD_TRACE_GRPC_ENABLED")
          .lifecycle(BUILD_TIME)
          .build();

  @Test
  void reachesNeitherTheConfigNorItsSources() throws IllegalAccessException {
    ConfigSource properties = source(JVM_PROP, "DD_TRACE_KAFKA_ENABLED", "false");
    ConfigSource environment =
        source(ENV, "DD_TRACE_CLASSES_EXCLUDED", "com.example.*", "DD_TRACE_GRPC_ENABLED", "true");
    Config build =
        Config.builder()
            .sources(properties, environment)
            .reporter(new RecordingConfigReporter())
            .diagnostics(new RecordingDiagnostics())
            .buildTime()
            .build();
    resolve(build, KAFKA);
    FrozenConfig frozen = freeze(build);
    resolve(build, EXCLUDES);
    family(build, INTEGRATIONS).get("grpc", false);

    Set<Object> reachable = reachable(frozen);

    for (Object object : reachable) {
      assertFalse(object == properties || object == environment, "reaches a source");
      assertFalse(
          object instanceof Config
              || object instanceof ConfigReporter
              || object instanceof ConfigDiagnostics
              || object instanceof KeySpec
              || object instanceof ConfigResolver,
          () -> "reaches " + object.getClass().getName());
    }
    Set<Object> values = new HashSet<>();
    for (Object object : reachable) {
      if (object instanceof String) {
        values.add(object);
      }
    }
    assertTrue(values.contains("false"));
    assertTrue(values.contains("com.example.*"));
    assertTrue(values.contains("true"));
    assertEquals(3, frozen.names.size());
  }

  /**
   * Walks the object graph from a root: the fields of non-JDK objects, the elements of arrays and
   * collections, and the keys and values of maps.
   */
  private static Set<Object> reachable(Object root) throws IllegalAccessException {
    Set<Object> reached = newSetFromMap(new IdentityHashMap<>());
    Deque<Object> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      Object object = pending.pop();
      if (!reached.add(object)) {
        continue;
      }
      Class<?> type = object.getClass();
      if (type.isArray()) {
        if (!type.getComponentType().isPrimitive()) {
          pushAll(pending, asList((Object[]) object));
        }
      } else if (object instanceof Map) {
        pushAll(pending, ((Map<?, ?>) object).keySet());
        pushAll(pending, ((Map<?, ?>) object).values());
      } else if (object instanceof Collection) {
        pushAll(pending, (Collection<?>) object);
      } else {
        for (Class<?> c = type; c != null && !isJdk(c); c = c.getSuperclass()) {
          for (Field field : c.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
              field.setAccessible(true);
              Object value = field.get(object);
              if (value != null) {
                pending.push(value);
              }
            }
          }
        }
      }
    }
    return reached;
  }

  private static void pushAll(Deque<Object> pending, Collection<?> objects) {
    for (Object object : objects) {
      if (object != null) {
        pending.push(object);
      }
    }
  }

  private static boolean isJdk(Class<?> type) {
    return type.getName().startsWith("java.");
  }
}
