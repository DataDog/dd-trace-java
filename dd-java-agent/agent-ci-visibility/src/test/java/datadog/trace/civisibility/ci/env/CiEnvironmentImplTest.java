package datadog.trace.civisibility.ci.env;

import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CiEnvironmentImplTest {

  @Test
  void testReturnsAnEnvironmentVariable() {
    Map<String, String> environmentVariables = singletonMap("MY_ENV_VAR", "MY_VALUE");
    CiEnvironmentImpl environment = new CiEnvironmentImpl(environmentVariables);

    assertEquals("MY_VALUE", environment.get("MY_ENV_VAR"));
  }

  @Test
  void testReturnsAllEnvironmentVariables() {
    Map<String, String> environmentVariables = new HashMap<>();
    environmentVariables.put("MY_ENV_VAR", "MY_VALUE");
    environmentVariables.put("MY_OTHER_ENV_VAR", "MY_OTHER_VALUE");
    CiEnvironmentImpl environment = new CiEnvironmentImpl(environmentVariables);

    Map<String, String> expected = new HashMap<>();
    expected.put("MY_ENV_VAR", "MY_VALUE");
    expected.put("MY_OTHER_ENV_VAR", "MY_OTHER_VALUE");
    assertEquals(expected, environment.get());
  }
}
