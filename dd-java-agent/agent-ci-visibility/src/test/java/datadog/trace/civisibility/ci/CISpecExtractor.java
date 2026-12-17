package datadog.trace.civisibility.ci;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import datadog.trace.api.DDTags;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Loads the shared CI provider specs ({@code ci/<provider>.json}) used by CI tags tests. */
class CISpecExtractor {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private static final Map<String, JsonComparator> CUSTOM_COMPARATORS = new HashMap<>();

  static {
    CUSTOM_COMPARATORS.put(
        DDTags.CI_ENV_VARS,
        (expected, actual) -> Objects.equals(parseJson(expected), parseJson(actual)));
    CUSTOM_COMPARATORS.put(
        Tags.CI_NODE_LABELS,
        (expected, actual) -> Objects.equals(parseSortedList(expected), parseSortedList(actual)));
  }

  static List<CISpec> extract(String ciProviderName) throws IOException {
    if ("unknown".equals(ciProviderName)) {
      return singletonList(new CISpec(ciProviderName, 0, emptyMap(), emptyMap()));
    }

    List<List<Map<String, Object>>> specs;
    try (InputStream specStream =
        CISpecExtractor.class
            .getClassLoader()
            .getResourceAsStream(String.format("ci/%s.json", ciProviderName))) {
      specs =
          OBJECT_MAPPER.readValue(
              specStream, new TypeReference<List<List<Map<String, Object>>>>() {});
    }

    List<CISpec> ciSpecs = new ArrayList<>();
    for (int idx = 0; idx < specs.size(); idx++) {
      List<Map<String, Object>> spec = specs.get(idx);
      ciSpecs.add(new CISpec(ciProviderName, idx, spec.get(0), spec.get(1)));
    }
    return ciSpecs;
  }

  private static Object parseJson(String json) throws IOException {
    return OBJECT_MAPPER.readValue(json, Object.class);
  }

  @SuppressWarnings("unchecked")
  private static List<String> parseSortedList(String json) throws IOException {
    List<String> list = new ArrayList<>((List<String>) parseJson(json));
    Collections.sort(list);
    return list;
  }

  /** Compares an expected tag value with the actual one, both encoded as JSON. */
  private interface JsonComparator {
    boolean test(String expected, String actual) throws IOException;
  }

  /** Mirrors Groovy truth for strings: non-null and non-empty. */
  private static boolean isPresent(String value) {
    return value != null && !value.isEmpty();
  }

  static class CISpec {

    private final String providerName;
    private final int idx;
    private final String testCaseName;
    private final Map<String, String> env;
    private final Map<String, String> tags;

    CISpec(String providerName, int idx, Map<String, ?> env, Map<String, ?> tags) {
      this.providerName = providerName;
      this.idx = idx;
      this.env = toStringValues(env);
      this.tags = toStringValues(tags);
      String caseName = this.env.get("DD_TEST_CASE_NAME");
      this.testCaseName = isPresent(caseName) ? " - " + caseName : "";
    }

    private static Map<String, String> toStringValues(Map<String, ?> map) {
      Map<String, String> result = new HashMap<>();
      map.forEach((key, value) -> result.put(key, value != null ? value.toString() : null));
      return result;
    }

    String getProviderName() {
      return providerName;
    }

    Map<String, String> getEnv() {
      return env;
    }

    Collection<String> getTagMismatches(Map<String, String> ciTags) throws IOException {
      Map<String, String> remainingTags = new HashMap<>(ciTags);
      Collection<String> mismatches = new ArrayList<>();

      for (Map.Entry<String, String> expectedTag : tags.entrySet()) {
        String tag = expectedTag.getKey();
        String expectedValue = expectedTag.getValue();
        String actualValue = remainingTags.remove(tag);

        if (isPresent(expectedValue) != isPresent(actualValue)) {
          mismatches.add(
              "tag "
                  + tag
                  + " is expected to have value \""
                  + expectedValue
                  + "\", but has value \""
                  + actualValue
                  + "\"");
        } else {
          JsonComparator customComparator = CUSTOM_COMPARATORS.get(tag);
          boolean success =
              customComparator != null
                  ? customComparator.test(expectedValue, actualValue)
                  : Objects.equals(actualValue, expectedValue);
          if (!success) {
            mismatches.add(
                "tag "
                    + tag
                    + " comparison failed. Expected:  \""
                    + expectedValue
                    + "\", actual: \""
                    + actualValue
                    + "\"");
          }
        }
      }
      if (!remainingTags.isEmpty()) {
        mismatches.add("unexpected tags: " + remainingTags);
      }
      return mismatches;
    }

    @Override
    public String toString() {
      return providerName + " " + idx + " " + testCaseName;
    }
  }
}
