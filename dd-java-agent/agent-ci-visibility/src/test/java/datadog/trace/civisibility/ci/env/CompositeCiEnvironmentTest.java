package datadog.trace.civisibility.ci.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CompositeCiEnvironmentTest {
  @Test
  void testUsesDelegate() {
    Map<String, String> environmentVariables =
        map("MY_ENV_VAR", "MY_VALUE", "MY_OTHER_ENV_VAR", "MY_OTHER_VALUE");
    CiEnvironmentImpl delegate = new CiEnvironmentImpl(environmentVariables);
    CompositeCiEnvironment environment = new CompositeCiEnvironment(delegate);

    assertEquals("MY_VALUE", environment.get("MY_ENV_VAR"));
    assertEquals(
        map("MY_ENV_VAR", "MY_VALUE", "MY_OTHER_ENV_VAR", "MY_OTHER_VALUE"),
        environment.get()
    );
  }

  @Test
  void testUsesMultipleDelegates() {
    CiEnvironmentImpl delegateA = new CiEnvironmentImpl(map("A", "1", "AA", "2"));
    CiEnvironmentImpl delegateB = new CiEnvironmentImpl(map("B", "3", "BB", "4"));
    CompositeCiEnvironment environment = new CompositeCiEnvironment(delegateA, delegateB);

    assertEquals("1", environment.get("A"));
    assertEquals("3", environment.get("B"));
    assertEquals(map("A", "1", "AA", "2", "B", "3", "BB", "4"), environment.get());
  }

  @Test
  void testDelegatesPriority() {
    CiEnvironmentImpl delegateA = new CiEnvironmentImpl(map("A", "1", "B", "2"));
    CiEnvironmentImpl delegateB = new CiEnvironmentImpl(map("B", "3", "C", "4"));
    CompositeCiEnvironment environment = new CompositeCiEnvironment(delegateA, delegateB);

    assertEquals("2", environment.get("B"));
    assertEquals(map("A", "1", "B", "2", "C", "4"), environment.get());
  }

  private static Map<String, String> map(String... keyValues) {
    Map<String, String> result = new HashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      result.put(keyValues[i], keyValues[i + 1]);
    }
    return result;
  }
}
