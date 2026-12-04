package datadog.trace.instrumentation.kotlin.coroutines;

import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.Instrumenter;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KotlinCoroutinesModuleTest {
  /**
   * The agent build generates its instrumenter index from this list, and the agent matches types
   * through the index: an instrumenter missing when CPA is off here is never applied when it is on.
   * This JVM runs with CPA off.
   */
  @Test
  void resumeInstrumentationIsListedWhenCpaIsOff() {
    Set<String> types = new HashSet<>();
    for (Instrumenter instrumenter : new KotlinCoroutinesModule().typeInstrumentations()) {
      if (instrumenter instanceof Instrumenter.ForSingleType) {
        types.add(((Instrumenter.ForSingleType) instrumenter).instrumentedType());
      }
      if (instrumenter instanceof Instrumenter.ForKnownTypes) {
        types.addAll(
            Arrays.asList(((Instrumenter.ForKnownTypes) instrumenter).knownMatchingTypes()));
      }
    }

    assertTrue(
        types.contains("kotlinx.coroutines.CancellableContinuationImpl"),
        "instrumented types: " + types);
    assertTrue(
        types.contains("kotlinx.coroutines.EventLoopImplBase$DelayedResumeTask")
            && types.contains("kotlinx.coroutines.EventLoopImplBase$DelayedRunnableTask"),
        "instrumented types: " + types);
  }
}
