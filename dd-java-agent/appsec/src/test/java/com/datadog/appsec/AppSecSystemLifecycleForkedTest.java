package com.datadog.appsec;

import static datadog.trace.api.config.AppSecConfig.APPSEC_ENABLED;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.api.gateway.RequestContextSlot.APPSEC;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadog.appsec.config.AppSecFeatures;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.metrics.api.Monitoring;
import datadog.remoteconfig.ConfigurationChangesTypedListener;
import datadog.remoteconfig.ConfigurationEndListener;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.Product;
import datadog.trace.api.gateway.InstrumentationGateway;
import datadog.trace.api.gateway.Subscription;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.test.util.PollingConditions;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AppSecSystemLifecycleForkedTest extends DDJavaSpecification {

  private static final long LIFECYCLE_TIMEOUT_SECONDS = 10;

  private final InstrumentationGateway gateway = new InstrumentationGateway();
  private final SubscriptionService subscriptions = gateway.getSubscriptionService(APPSEC);
  private final ConfigurationPoller poller = mock(ConfigurationPoller.class);
  private final SharedCommunicationObjects communication = mock(SharedCommunicationObjects.class);
  private final CountDownLatch gatewayPaused = new CountDownLatch(1);
  private final CountDownLatch resumeGateway = new CountDownLatch(1);

  @BeforeEach
  void setUp() {
    when(communication.configurationPoller(any())).thenReturn(poller);
    communication.monitoring = Monitoring.DISABLED;
  }

  @AfterEach
  void tearDown() {
    resumeGateway.countDown();
    AppSecSystem.stop();
  }

  @Test
  void duplicateStartKeepsTheExistingCallback() {
    AppSecSystem.start(subscriptions, communication);
    Object callback = requestStartedCallback();
    assertNotNull(callback);

    AppSecSystem.start(subscriptions, communication);

    assertTrue(AppSecSystem.isActive());
    assertSame(callback, requestStartedCallback());
  }

  @Test
  void concurrentStartsShareTheGateway() throws Exception {
    SubscriptionService pausedRegistration = pauseGatewayRegistration();

    runOverlappingLifecycleCalls(
        () -> AppSecSystem.start(pausedRegistration, communication),
        () -> AppSecSystem.start(subscriptions, communication));

    assertTrue(AppSecSystem.isActive());
    assertNotNull(requestStartedCallback());
  }

  @Test
  void canRestartOnTheSameGatewayAfterStop() {
    AppSecSystem.start(subscriptions, communication);
    Object first = requestStartedCallback();
    assertNotNull(first);

    AppSecSystem.stop();
    assertNull(requestStartedCallback());
    AppSecSystem.start(subscriptions, communication);

    Object restarted = requestStartedCallback();
    assertNotNull(restarted);
    assertNotSame(first, restarted);
  }

  @Test
  void stopWaitsForStartupToFinish() throws Exception {
    SubscriptionService pausedRegistration = pauseGatewayRegistration();

    runOverlappingLifecycleCalls(
        () -> AppSecSystem.start(pausedRegistration, communication), AppSecSystem::stop);

    assertFalse(AppSecSystem.isStarted());
    assertNull(requestStartedCallback());
  }

  @Test
  void restartWaitsForGatewayCleanup() throws Exception {
    SubscriptionService pausedReset = mock(SubscriptionService.class, delegatesTo(subscriptions));
    doAnswer(
            invocation -> {
              gatewayPaused.countDown();
              resumeGateway.await();
              subscriptions.reset();
              return null;
            })
        .when(pausedReset)
        .reset();

    AppSecSystem.start(pausedReset, communication);
    Object first = requestStartedCallback();
    assertNotNull(first);

    runOverlappingLifecycleCalls(
        AppSecSystem::stop, () -> AppSecSystem.start(subscriptions, communication));

    Object restarted = requestStartedCallback();
    assertNotNull(restarted);
    assertNotSame(first, restarted);
    assertTrue(AppSecSystem.isActive());
  }

  @Test
  @WithConfig(key = APPSEC_ENABLED, value = "inactive")
  @SuppressWarnings({"unchecked", "rawtypes"})
  void duplicateStartPreservesRemoteConfigActivation() throws IOException {
    AppSecSystem.start(subscriptions, communication);
    Object callback = requestStartedCallback();
    assertNotNull(callback);
    assertFalse(AppSecSystem.isActive());

    AppSecSystem.start(subscriptions, communication);

    ArgumentCaptor<ConfigurationChangesTypedListener> featuresListener =
        forClass(ConfigurationChangesTypedListener.class);
    ArgumentCaptor<ConfigurationEndListener> configEndListener =
        forClass(ConfigurationEndListener.class);
    verify(poller).addListener(eq(Product.ASM_FEATURES), any(), featuresListener.capture());
    verify(poller).addConfigurationEndListener(configEndListener.capture());

    AppSecFeatures features = new AppSecFeatures();
    features.asm = new AppSecFeatures.Asm();
    features.asm.enabled = true;
    featuresListener.getValue().accept("asm-features", features, null);
    configEndListener.getValue().onConfigurationEnd();

    assertTrue(AppSecSystem.isActive());
    assertSame(callback, requestStartedCallback());
  }

  private Object requestStartedCallback() {
    return gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
  }

  private SubscriptionService pauseGatewayRegistration() {
    SubscriptionService pausedRegistration =
        mock(SubscriptionService.class, delegatesTo(subscriptions));
    doAnswer(
            invocation -> {
              Subscription registration =
                  subscriptions.registerCallback(
                      EVENTS.requestStarted(), invocation.getArgument(1));
              gatewayPaused.countDown();
              resumeGateway.await();
              return registration;
            })
        .when(pausedRegistration)
        .registerCallback(eq(EVENTS.requestStarted()), any());
    return pausedRegistration;
  }

  private void runOverlappingLifecycleCalls(Runnable first, Runnable second) throws Exception {
    FutureTask<Void> firstTask = new FutureTask<>(first, null);
    FutureTask<Void> secondTask = new FutureTask<>(second, null);
    Thread firstThread = new Thread(firstTask, "appsec-test-first-lifecycle-call");
    Thread secondThread = new Thread(secondTask, "appsec-test-second-lifecycle-call");
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    firstThread.setDaemon(true);
    secondThread.setDaemon(true);

    try {
      firstThread.start();
      if (!gatewayPaused.await(LIFECYCLE_TIMEOUT_SECONDS, SECONDS)) {
        if (firstTask.isDone()) {
          firstTask.get(LIFECYCLE_TIMEOUT_SECONDS, SECONDS);
        }
        fail("First lifecycle call did not reach the gateway checkpoint");
      }

      secondThread.start();
      new PollingConditions(LIFECYCLE_TIMEOUT_SECONDS)
          .eventually(() -> {
            if (!secondTask.isDone()) {
              ThreadInfo secondInfo = threads.getThreadInfo(secondThread.getId());
              assertNotNull(secondInfo, "Second lifecycle thread is not observable");
              assertEquals(
                  firstThread.getId(),
                  secondInfo.getLockOwnerId(),
                  "Second lifecycle call is not waiting for the first thread's lock");
            }
          });
      if (secondTask.isDone()) {
        secondTask.get(LIFECYCLE_TIMEOUT_SECONDS, SECONDS);
        fail("Second lifecycle call completed while the gateway was paused");
      }

      resumeGateway.countDown();
      firstTask.get(LIFECYCLE_TIMEOUT_SECONDS, SECONDS);
      secondTask.get(LIFECYCLE_TIMEOUT_SECONDS, SECONDS);
    } finally {
      resumeGateway.countDown();
      firstThread.join(SECONDS.toMillis(LIFECYCLE_TIMEOUT_SECONDS));
      secondThread.join(SECONDS.toMillis(LIFECYCLE_TIMEOUT_SECONDS));
    }
  }
}
