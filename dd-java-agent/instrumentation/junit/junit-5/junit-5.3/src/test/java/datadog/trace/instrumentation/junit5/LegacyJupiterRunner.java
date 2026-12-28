package datadog.trace.instrumentation.junit5;

import static datadog.trace.instrumentation.junit5.JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX;
import static org.example.TestTemplateRetryCases.ATTEMPTS_TO_PASS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.example.TestTemplateRetryCases;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.EngineDiscoveryRequest;
import org.junit.platform.engine.EngineExecutionListener;
import org.junit.platform.engine.ExecutionRequest;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

public final class LegacyJupiterRunner {
  private LegacyJupiterRunner() {}

  public static void execute(String platform) throws Exception {
    URL engine = new File(System.getProperty("legacy.junit.platform." + platform)).toURI().toURL();
    URL[] urls = {engine, location(LegacyJupiterRunner.class)};
    ClassLoader original = Thread.currentThread().getContextClassLoader();
    // The agent instruments these classes as the legacy engine loads, just as in an application.
    try (URLClassLoader loader =
        new URLClassLoader(urls, null) {
          /** Keeps Gradle's newer JUnit out of Muzzle's resource lookup. */
          @Override
          public URL getResource(String name) {
            URL local = super.getResource(name);
            return local != null || name.startsWith("org/junit/")
                ? local
                : original.getResource(name);
          }

          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.junit.")
                || name.startsWith(TestTemplateRetryCases.class.getName())
                || name.startsWith(LegacyJupiterRunner.class.getName())) {
              return super.loadClass(name, resolve);
            }
            Class<?> injected = findLoadedClass(name);
            return injected != null ? injected : original.loadClass(name);
          }
        }) {
      Thread.currentThread().setContextClassLoader(loader);
      assertEquals(engine, location(loader.loadClass(JupiterTestEngine.class.getName())));
      loader
          .loadClass(Replay.class.getName())
          .asSubclass(Runnable.class)
          .getConstructor()
          .newInstance()
          .run();
    } finally {
      Thread.currentThread().setContextClassLoader(original);
    }
  }

  private static URL location(Class<?> type) {
    return type.getProtectionDomain().getCodeSource().getLocation();
  }

  public static final class Replay implements Runnable, EngineExecutionListener {
    private static final int LEAF_COUNT = 3;

    private final Map<UniqueId, TestDescriptor> expectedRetries = new HashMap<>();
    private final Set<UniqueId> registeredRetries = new HashSet<>();
    private int passed;
    private int aborted;
    private final Set<UniqueId> executions = new HashSet<>();

    @Override
    public void run() {
      JupiterTestEngine engine = new JupiterTestEngine();
      EngineDiscoveryRequest request =
          LauncherDiscoveryRequestBuilder.request()
              .selectors(DiscoverySelectors.selectClass(TestTemplateRetryCases.class))
              .build();
      TestDescriptor root = engine.discover(request, UniqueId.forEngine(engine.getId()));
      try {
        engine.execute(new ExecutionRequest(root, this, request.getConfigurationParameters()));
        int retryCount = LEAF_COUNT * (ATTEMPTS_TO_PASS - 1);
        assertEquals(LEAF_COUNT * ATTEMPTS_TO_PASS, executions.size());
        assertEquals(retryCount, registeredRetries.size());
        assertEquals(LEAF_COUNT, passed);
        assertEquals(retryCount, aborted);
        assertEquals(0, expectedRetries.size());
        assertEquals(ATTEMPTS_TO_PASS, TestTemplateRetryCases.methodExecutions);
        assertEquals(ATTEMPTS_TO_PASS, TestTemplateRetryCases.templateExecutions);
        assertEquals(ATTEMPTS_TO_PASS, TestTemplateRetryCases.dynamicExecutions);
        assertEquals(1, TestTemplateRetryCases.displayNameCalls);
      } finally {
        TestEventsHandlerHolder.stop();
      }
    }

    @Override
    public void executionStarted(TestDescriptor descriptor) {
      if (descriptor.isTest()) {
        assertTrue(executions.add(descriptor.getUniqueId()));
        TestDescriptor original = expectedRetries.remove(descriptor.getUniqueId());
        if (original == null) {
          for (int retry = 1; retry < ATTEMPTS_TO_PASS; retry++) {
            expectedRetries.put(
                descriptor.getUniqueId().append(RETRY_DESCRIPTOR_ID_SUFFIX, String.valueOf(retry)),
                descriptor);
          }
        } else {
          assertSame(original.getParent().get(), descriptor.getParent().get());
        }
      }
    }

    @Override
    public void executionFinished(TestDescriptor descriptor, TestExecutionResult result) {
      if (descriptor.isTest()) {
        if (result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
          passed++;
        } else if (result.getStatus() == TestExecutionResult.Status.ABORTED) {
          aborted++;
        }
      }
    }

    /** Records retry IDs separately from the dynamic tests registered by Jupiter. */
    @Override
    public void dynamicTestRegistered(TestDescriptor descriptor) {
      UniqueId id = descriptor.getUniqueId();
      List<UniqueId.Segment> segments = id.getSegments();
      if (RETRY_DESCRIPTOR_ID_SUFFIX.equals(segments.get(segments.size() - 1).getType())) {
        assertTrue(expectedRetries.containsKey(id));
        assertTrue(registeredRetries.add(id));
      }
    }

    @Override
    public void executionSkipped(TestDescriptor descriptor, String reason) {}

    @Override
    public void reportingEntryPublished(TestDescriptor descriptor, ReportEntry entry) {}
  }
}
