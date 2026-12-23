package datadog.trace.api.profiling;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProfilingUploadPeriodTest {

  @AfterEach
  void tearDown() {
    ProfilingUploadPeriod.reset();
  }

  @Test
  void listenersAreNotifiedOfTheChangesOnly() {
    List<Long> notified = new ArrayList<>();
    ProfilingUploadPeriod.addListener(notified::add);

    ProfilingUploadPeriod.set(60);
    ProfilingUploadPeriod.set(60);
    ProfilingUploadPeriod.set(0);
    ProfilingUploadPeriod.set(15);

    assertEquals(asList(60L, 15L), notified);
  }

  @Test
  void aNewListenerIsNotifiedOfThePeriodSetBefore() {
    ProfilingUploadPeriod.set(30);
    List<Long> notified = new ArrayList<>();

    ProfilingUploadPeriod.addListener(notified::add);

    assertEquals(singletonList(30L), notified);
  }

  @Test
  void aNewListenerIsNotNotifiedWhileThePeriodIsNotSet() {
    List<Long> notified = new ArrayList<>();

    ProfilingUploadPeriod.addListener(notified::add);

    assertEquals(new ArrayList<>(), notified);
  }
}
