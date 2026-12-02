package completablefuture;

import static datadog.trace.agent.test.scopediag.ScopeDiagnosticsCheck.ACTIVATE_AFTER_RESOLVE;
import static datadog.trace.agent.test.scopediag.ScopeDiagnosticsCheck.DOUBLE_FINISH;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.scopediag.TrackScopeContinuations;
import datadog.trace.bootstrap.InstrumentationErrors;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An allOf relay whose two inputs complete on two pool threads at once is fired by both threads;
 * the JDK reads the relay's inputs once and the winner clears them. Forked: a fresh JVM, so the
 * relay's tryFire is still interpreted when it is excluded from compilation, and the advice's two
 * reads of a cleared field are not folded into one.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@TrackScopeContinuations(
    disabledChecks = {ACTIVATE_AFTER_RESOLVE, DOUBLE_FINISH},
    reason =
        "both threads firing one relay resume its continuation; ConcurrentState reports the late"
            + " resume and the second release, which happen with CPA off too")
class CompletableFutureLogicalTaskRaceForkedTest extends AbstractInstrumentationTest {
  private static final int REPS = 200;
  private static final int INPUTS = 100;
  // LogicalTasks samples at most 10 roots per second
  private static final long REP_PAUSE_MILLIS = 110;

  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService executor;

  @BeforeAll
  static void keepRelayInterpreted() throws Exception {
    assumeFalse(
        System.getProperty("java.specification.version").startsWith("1."),
        "compiler directives need JDK 9+");
    Path directives = Files.createTempFile("cpa-relay", ".json");
    String relay = "java/util/concurrent/CompletableFuture$BiRelay.tryFire";
    Files.write(
        directives,
        ("[{match: \""
                + relay
                + "\", Exclude: true}, {match: \"*.*\", inline: \"-"
                + relay
                + "\"}]")
            .getBytes(UTF_8));
    Object out =
        ManagementFactory.getPlatformMBeanServer()
            .invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"),
                "compilerDirectivesAdd",
                new Object[] {new String[] {directives.toString()}},
                new String[] {String[].class.getName()});
    Files.delete(directives);
    assertTrue(String.valueOf(out).contains("2 compiler directives added"), String.valueOf(out));
  }

  @BeforeEach
  void installEngine() {
    assertTrue(LogicalTasks.CONFIGURED);
    LogicalTasks installed =
        new LogicalTasks(
            new CompletableFutureLogicalTaskForkedTest.RecordingSink(),
            1.0,
            2000,
            SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
    AtomicInteger threads = new AtomicInteger();
    executor =
        Executors.newFixedThreadPool(
            4, r -> new Thread(r, "cpa-pool-" + threads.incrementAndGet()));
  }

  @AfterEach
  void uninstallEngine() {
    LogicalTasks.uninstall((LogicalTasks) engine);
    executor.shutdownNow();
  }

  @Test
  void relayFiredByTwoThreadsAtOnceThrowsNothingInTheAdvice() throws Exception {
    for (int rep = 0; rep < REPS; rep++) {
      fanIn();
      assertTrue(InstrumentationErrors.noErrors(), InstrumentationErrors::describeErrors);
      Thread.sleep(REP_PAUSE_MILLIS);
    }
  }

  /** {@link #INPUTS} inputs completed together on the pool, joined by one allOf under a root. */
  private void fanIn() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      assertNotNull(LogicalTasks.currentTask(), "the root is CPA-sampled");
      List<CompletableFuture<String>> inputs = new ArrayList<>();
      for (int i = 0; i < INPUTS; i++) {
        inputs.add(
            CompletableFuture.supplyAsync(
                    () -> {
                      try {
                        release.await(10, SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return "v";
                    },
                    executor)
                .thenApply(v -> v));
      }
      result = CompletableFuture.allOf(inputs.toArray(new CompletableFuture<?>[0]));
      release.countDown();
    }
    result.get(10, SECONDS);
    root.finish();
  }
}
