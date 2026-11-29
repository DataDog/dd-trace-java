package datadog.trace.civisibility;

import static datadog.trace.civisibility.CiVisibilityCoverageServices.usesLineProbes;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.api.Config;
import org.junit.jupiter.api.Test;

class CiVisibilityCoverageServicesTest {

  @Test
  void lineProbesNeedTheRepositoryRoot() {
    Config config = mock(Config.class);
    when(config.isCiVisibilityCoverageLineProbesEnabled()).thenReturn(true);

    assertTrue(usesLineProbes(config, "/checkouts/repo"));
    assertFalse(usesLineProbes(config, null));
  }

  @Test
  void lineProbesStayOffWithoutTheSwitch() {
    Config config = mock(Config.class);
    when(config.isCiVisibilityCoverageLineProbesEnabled()).thenReturn(false);

    assertFalse(usesLineProbes(config, "/checkouts/repo"));
  }
}
