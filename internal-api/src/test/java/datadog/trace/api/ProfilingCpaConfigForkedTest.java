package datadog.trace.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Forked: {@link Config} is read once per JVM. The defaults are the ones documented for CPA. */
class ProfilingCpaConfigForkedTest {
  @Test
  void defaultsComeFromTheStressAndLiveRuns() {
    Config config = Config.get();

    assertEquals(5000, config.getProfilingCpaBudget(), "live heavy requests: at most 5330 events");
    assertEquals(20000, config.getProfilingCpaBudgetMax());
    assertEquals(10000, config.getProfilingCpaBudgetExtraRate());
    assertEquals(500, config.getProfilingCpaBudgetExtraChunk());
    assertEquals(256, config.getProfilingCpaChildCap());
    assertEquals(600, config.getProfilingCpaTtl());
  }
}
