package datadog.trace.instrumentation.openai_java;

import static java.util.Collections.emptyMap;

import com.openai.core.JsonValue;
import java.lang.reflect.Method;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the free-form properties of openai-java model objects across SDK major versions.
 *
 * <p>The instrumentation compiles against 3.0.1 and must link against 3.x, 4.x and 5.x. Most model
 * fields have a stable {@code _field()} accessor that returns {@code JsonField}, so use those
 * directly. The properties accessor has no stable name, so this class finds it reflectively. See
 * {@link FunctionCallOutputExtractor} for the {@code FunctionCallOutput} accessors.
 */
public final class OpenAiCompat {
  private static final Logger log = LoggerFactory.getLogger(OpenAiCompat.class);

  /**
   * openai-java 3.x has only {@code _additionalProperties()}. 4.x has both. 5.x removed {@code
   * _additionalProperties()} and keeps only {@code _allProperties()}.
   */
  private static final ClassValue<Method> PROPERTIES_ACCESSOR =
      new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
          for (String name : new String[] {"_allProperties", "_additionalProperties"}) {
            try {
              return type.getMethod(name);
            } catch (NoSuchMethodException ignored) {
              // try the next name
            }
          }
          return null;
        }
      };

  private OpenAiCompat() {}

  /** Returns the free-form properties of a model object, such as a JSON schema or variables. */
  @SuppressWarnings("unchecked")
  public static Map<String, JsonValue> allProperties(Object model) {
    if (model == null) {
      return emptyMap();
    }
    Method accessor = PROPERTIES_ACCESSOR.get(model.getClass());
    if (accessor == null) {
      return emptyMap();
    }
    try {
      Object result = accessor.invoke(model);
      return result instanceof Map ? (Map<String, JsonValue>) result : emptyMap();
    } catch (Exception e) {
      log.debug("Failed to read properties of {}", model.getClass().getName(), e);
      return emptyMap();
    }
  }
}
