package datadog.config.source;

import static datadog.config.ConfigOrigin.CODE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MapConfigSourceTest {
  @Test
  void readsCopyOfMapByExactName() {
    Map<String, String> values = new HashMap<>();
    values.put("DD_SERVICE", "my-service");

    MapConfigSource source = new MapConfigSource(values, CODE);
    values.put("DD_SERVICE", "changed");
    values.put("DD_ENV", "later");

    assertEquals("my-service", source.get("DD_SERVICE"));
    assertNull(source.get("dd.service"));
    assertNull(source.get("DD_ENV"));
  }

  @Test
  void hasGivenOriginAndNoConfigId() {
    MapConfigSource source = new MapConfigSource(new HashMap<>(), CODE);

    assertEquals(CODE, source.origin());
    assertNull(source.configId());
  }
}
