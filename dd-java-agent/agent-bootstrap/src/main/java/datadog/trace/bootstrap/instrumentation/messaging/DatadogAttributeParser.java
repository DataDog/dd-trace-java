package datadog.trace.bootstrap.instrumentation.messaging;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static java.nio.charset.StandardCharsets.UTF_8;

import datadog.trace.bootstrap.instrumentation.api.AgentPropagation;
import datadog.trace.util.Base64Decoding;
import java.nio.ByteBuffer;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Parses trace context from an embedded '_datadog' message attribute. */
public final class DatadogAttributeParser {
  private static final Logger log = LoggerFactory.getLogger(DatadogAttributeParser.class);

  private static final String TAGS_KEY = "x-datadog-tags";
  private static final String LLMOBS_TAG_PREFIX = "_dd.p.llmobs_";
  private static final String TRACE_ID_KEY = "x-datadog-trace-id";
  private static final String PARENT_ID_KEY = "x-datadog-parent-id";
  private static final String SAMPLING_PRIORITY_KEY = "x-datadog-sampling-priority";
  private static final String PATHWAY_CONTEXT_KEY = "dd-pathway-ctx-base64";

  /** Parses trace context properties from the given JSON and passes them to the classifier. */
  public static void forEachProperty(AgentPropagation.KeyClassifier classifier, String json) {
    if (null == json) {
      return;
    }
    try {
      if (acceptJsonProperty(classifier, json, TRACE_ID_KEY)) {
        acceptJsonProperty(classifier, json, PARENT_ID_KEY);
        acceptJsonProperty(classifier, json, SAMPLING_PRIORITY_KEY);
        acceptLlmObsPropagationTags(classifier, json);
      }
      if (traceConfig().isDataStreamsEnabled()) {
        acceptJsonProperty(classifier, json, PATHWAY_CONTEXT_KEY);
      }
    } catch (Exception e) {
      log.debug("Problem extracting _datadog context", e);
    }
  }

  /** Parses trace context properties from the given map and passes them to the classifier. */
  public static void forEachProperty(
      AgentPropagation.KeyClassifier classifier, Map<String, ?> properties) {
    if (null == properties || properties.isEmpty()) {
      return;
    }
    try {
      if (acceptMapProperty(classifier, properties, TRACE_ID_KEY)) {
        acceptMapProperty(classifier, properties, PARENT_ID_KEY);
        acceptMapProperty(classifier, properties, SAMPLING_PRIORITY_KEY);
        acceptLlmObsPropagationTags(classifier, properties);
      }
      if (traceConfig().isDataStreamsEnabled()) {
        acceptMapProperty(classifier, properties, PATHWAY_CONTEXT_KEY);
      }
    } catch (Exception e) {
      log.debug("Problem extracting _datadog context", e);
    }
  }

  /** Parses trace context properties from the given JSON and passes them to the classifier. */
  public static void forEachProperty(AgentPropagation.KeyClassifier classifier, ByteBuffer json) {
    if (null == json) {
      return;
    }
    try {
      String jsonStr;
      // peak at the first character to know if we're dealing with json or base64 (since '{' is not
      // a valid b64 char).
      if (json.get(0) == '{') {
        jsonStr = UTF_8.decode(json).toString();
      } else {
        // TODO remove this branch once we are sure that this is never happening.
        // passing a base64 string in a byte buffer is a nonsense, since the base64 is a less
        // efficient representation.
        ByteBuffer decoded = Base64Decoding.decode(json);
        if (decoded == null) {
          log.debug("Problem decoding _datadog context");
          return;
        }
        jsonStr = UTF_8.decode(decoded).toString();
      }
      forEachProperty(classifier, jsonStr);
    } catch (Exception e) {
      log.debug("Problem decoding _datadog context", e);
    }
  }

  /**
   * Forwards the {@code _dd.p.llmobs_*} propagation tags out of {@code x-datadog-tags}, dropping
   * the rest.
   */
  private static void acceptLlmObsPropagationTags(
      AgentPropagation.KeyClassifier classifier, String json) {
    forwardLlmObsTags(classifier, jsonPropertyValue(json, TAGS_KEY));
  }

  private static void acceptLlmObsPropagationTags(
      AgentPropagation.KeyClassifier classifier, Map<String, ?> properties) {
    Object tags = properties.get(TAGS_KEY);
    if (tags instanceof String) {
      forwardLlmObsTags(classifier, (String) tags);
    }
  }

  private static void forwardLlmObsTags(AgentPropagation.KeyClassifier classifier, String tags) {
    // Nothing to forward is the common case, and it costs a scan rather than a parse.
    if (null == tags || !tags.contains(LLMOBS_TAG_PREFIX)) {
      return;
    }
    StringBuilder filtered = null;
    int start = 0;
    while (start < tags.length()) {
      int end = tags.indexOf(',', start);
      if (end < 0) {
        end = tags.length();
      }
      if (tags.startsWith(LLMOBS_TAG_PREFIX, start)) {
        if (null == filtered) {
          filtered = new StringBuilder(tags.length());
        } else {
          filtered.append(',');
        }
        filtered.append(tags, start, end);
      }
      start = end + 1;
    }
    if (null != filtered) {
      classifier.accept(TAGS_KEY, filtered.toString());
    }
  }

  private static boolean acceptJsonProperty(
      AgentPropagation.KeyClassifier classifier, String json, String key) {
    String value = jsonPropertyValue(json, key);
    return null != value && classifier.accept(key, value);
  }

  private static boolean acceptMapProperty(
      AgentPropagation.KeyClassifier classifier, Map<String, ?> properties, String key) {
    Object value = properties.get(key);
    return value instanceof String && classifier.accept(key, (String) value);
  }

  // Simple parser that assumes values are JSON strings that don't contain escaped quotes
  private static String jsonPropertyValue(String json, String key) {
    int keyStart = indexOfPropertyName(json, key);
    if (keyStart > 0) {
      int separator = json.indexOf(':', keyStart + key.length());
      if (separator > 0) {
        int valueStart = json.indexOf('"', separator + 1);
        if (valueStart > 0) {
          int valueEnd = json.indexOf('"', valueStart + 1);
          if (valueEnd > 0) {
            return json.substring(valueStart + 1, valueEnd);
          }
        }
      }
    }
    return null;
  }

  /**
   * Finds where {@code key} is used as a property name, that is quoted on both sides, skipping any
   * copy of the same text that sits inside a value. The {@code x-datadog-tags} header now carries
   * application-supplied values, so a value can contain whatever the application named its ML app
   * or session, including the name of another property.
   */
  private static int indexOfPropertyName(String json, String key) {
    int from = 0;
    while (true) {
      int at = json.indexOf(key, from);
      if (at < 1) {
        return -1;
      }
      int after = at + key.length();
      if ('"' == json.charAt(at - 1) && after < json.length() && '"' == json.charAt(after)) {
        return at;
      }
      from = after;
    }
  }
}
