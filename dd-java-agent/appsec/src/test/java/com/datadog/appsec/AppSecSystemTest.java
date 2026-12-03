package com.datadog.appsec;

import static com.datadog.appsec.TestResources.readResource;
import static com.datadog.appsec.gateway.AppSecRequestContextTestBridge.getRequestHeaders;
import static com.datadog.appsec.gateway.AppSecRequestContextTestBridge.getResponseHeaders;
import static com.datadog.appsec.gateway.AppSecRequestContextTestBridge.transferCollectedEvents;
import static datadog.trace.api.config.AppSecConfig.APPSEC_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_IP_ADDR_HEADER;
import static datadog.trace.api.config.AppSecConfig.APPSEC_RULES_FILE;
import static datadog.trace.api.gateway.Events.EVENTS;
import static datadog.trace.api.gateway.RequestContextSlot.APPSEC;
import static datadog.trace.test.junit.utils.config.WithConfigExtension.injectSysConfig;
import static java.lang.Thread.State.BLOCKED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadog.appsec.config.AppSecFeatures;
import com.datadog.appsec.event.EventProducerService;
import com.datadog.appsec.gateway.AppSecRequestContext;
import com.datadog.appsec.report.AppSecEvent;
import com.datadog.appsec.util.AbortStartupException;
import datadog.communication.ddagent.DDAgentFeaturesDiscovery;
import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.metrics.api.Monitoring;
import datadog.remoteconfig.ConfigurationChangesTypedListener;
import datadog.remoteconfig.ConfigurationEndListener;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.Product;
import datadog.remoteconfig.state.ConfigKey;
import datadog.remoteconfig.state.ProductListener;
import datadog.trace.api.Config;
import datadog.trace.api.TagMap;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.InstrumentationGateway;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.util.DDJavaSpecification;
import datadog.trace.test.util.PollingConditions;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.BiFunction;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class AppSecSystemTest extends DDJavaSpecification {

  private final SubscriptionService subService = mock(SubscriptionService.class);
  private final ConfigurationPoller poller = mock(ConfigurationPoller.class);

  @AfterEach
  void tearDown() {
    AppSecSystem.stop();
  }

  @Test
  void registersPowerwafModule() {
    // when
    AppSecSystem.start(subService, sharedCommunicationObjects());

    // then
    assertTrue(AppSecSystem.getStartedModulesInfo().contains("ddwaf"));
  }

  @Test
  void duplicateStartKeepsTheExistingCallback() {
    InstrumentationGateway gateway = new InstrumentationGateway();
    SubscriptionService subscriptions = gateway.getSubscriptionService(APPSEC);
    AppSecSystem.start(subscriptions, sharedCommunicationObjects());
    Object callback = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
    assertNotNull(callback);

    AppSecSystem.start(subscriptions, sharedCommunicationObjects());

    assertTrue(AppSecSystem.isActive());
    assertSame(callback, gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted()));
  }

  @Test
  void concurrentStartsShareTheGateway() throws Exception {
    InstrumentationGateway gateway = new InstrumentationGateway();
    SubscriptionService subscriptions = gateway.getSubscriptionService(APPSEC);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    Callable<Void> startAppSec =
        () -> {
          ready.countDown();
          assertTrue(start.await(10, SECONDS));
          AppSecSystem.start(subscriptions, sharedCommunicationObjects());
          return null;
        };

    try {
      Future<Void> first = executor.submit(startAppSec);
      Future<Void> second = executor.submit(startAppSec);
      assertTrue(ready.await(10, SECONDS));
      start.countDown();
      first.get(10, SECONDS);
      second.get(10, SECONDS);
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, SECONDS));
    }

    assertTrue(AppSecSystem.isActive());
    assertNotNull(gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted()));
  }

  @Test
  void canRestartOnTheSameGatewayAfterStop() {
    InstrumentationGateway gateway = new InstrumentationGateway();
    SubscriptionService subscriptions = gateway.getSubscriptionService(APPSEC);
    AppSecSystem.start(subscriptions, sharedCommunicationObjects());
    Object first = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
    assertNotNull(first);

    AppSecSystem.stop();
    assertNull(gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted()));
    AppSecSystem.start(subscriptions, sharedCommunicationObjects());

    Object restarted = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
    assertNotNull(restarted);
    assertNotSame(first, restarted);
  }

  @Test
  void restartWaitsForGatewayCleanup() throws Exception {
    InstrumentationGateway gateway = new InstrumentationGateway();
    SubscriptionService gatewaySubscriptions = gateway.getSubscriptionService(APPSEC);
    SubscriptionService pausedSubscriptions =
        mock(SubscriptionService.class, delegatesTo(gatewaySubscriptions));
    CountDownLatch resetEntered = new CountDownLatch(1);
    CountDownLatch allowReset = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              resetEntered.countDown();
              assertTrue(allowReset.await(10, SECONDS), "Gateway cleanup was never released");
              gatewaySubscriptions.reset();
              return null;
            })
        .when(pausedSubscriptions)
        .reset();

    AppSecSystem.start(pausedSubscriptions, sharedCommunicationObjects());
    Object first = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
    assertNotNull(first);

    SharedCommunicationObjects restartCommunication = sharedCommunicationObjects();
    FutureTask<Void> stop = new FutureTask<>(AppSecSystem::stop, null);
    FutureTask<Void> restart =
        new FutureTask<>(
            () -> AppSecSystem.start(gatewaySubscriptions, restartCommunication), null);
    Thread stopThread = new Thread(stop, "appsec-test-stop");
    Thread restartThread = new Thread(restart, "appsec-test-restart");
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    stopThread.setDaemon(true);
    restartThread.setDaemon(true);

    try {
      stopThread.start();
      assertTrue(resetEntered.await(10, SECONDS), "Shutdown did not reach gateway cleanup");
      restartThread.start();
      // Observe the overlap before allowing shutdown to clear the original callback.
      new PollingConditions(10)
          .eventually(() -> {
            ThreadInfo restartInfo = threads.getThreadInfo(restartThread.getId());
            assertTrue(
                restart.isDone()
                    || (restartInfo != null
                        && restartInfo.getThreadState() == BLOCKED
                        && restartInfo.getLockOwnerId() == stopThread.getId()));
          });
      if (restart.isDone()) {
        restart.get(10, SECONDS);
        fail("Startup returned while gateway cleanup was paused");
      }

      allowReset.countDown();
      stop.get(10, SECONDS);
      restart.get(10, SECONDS);

      Object restarted = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
      assertNotNull(restarted);
      assertNotSame(first, restarted);
      assertTrue(AppSecSystem.isActive());
    } finally {
      allowReset.countDown();
      stopThread.join(SECONDS.toMillis(10));
      restartThread.join(SECONDS.toMillis(10));
    }
  }

  @Test
  @WithConfig(key = APPSEC_ENABLED, value = "inactive")
  @SuppressWarnings({"unchecked", "rawtypes"})
  void duplicateStartPreservesRemoteConfigActivation() throws IOException {
    InstrumentationGateway gateway = new InstrumentationGateway();
    SubscriptionService subscriptions = gateway.getSubscriptionService(APPSEC);
    AppSecSystem.start(subscriptions, sharedCommunicationObjects());
    Object callback = gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted());
    assertNotNull(callback);
    assertFalse(AppSecSystem.isActive());

    AppSecSystem.start(subscriptions, sharedCommunicationObjects());

    ArgumentCaptor<ConfigurationChangesTypedListener> featuresListener =
        ArgumentCaptor.forClass(ConfigurationChangesTypedListener.class);
    ArgumentCaptor<ConfigurationEndListener> configEndListener =
        ArgumentCaptor.forClass(ConfigurationEndListener.class);
    verify(poller).addListener(eq(Product.ASM_FEATURES), any(), featuresListener.capture());
    verify(poller).addConfigurationEndListener(configEndListener.capture());

    AppSecFeatures features = new AppSecFeatures();
    features.asm = new AppSecFeatures.Asm();
    features.asm.enabled = true;
    featuresListener.getValue().accept("asm-features", features, null);
    configEndListener.getValue().onConfigurationEnd();

    assertTrue(AppSecSystem.isActive());
    assertSame(callback, gateway.getCallbackProvider(APPSEC).getCallback(EVENTS.requestStarted()));
  }

  @Test
  @WithConfig(key = APPSEC_RULES_FILE, value = "/file/that/does/not/exist")
  void throwsIfCustomConfigDoesNotExist() {
    // when
    AbortStartupException exception =
        assertThrows(
            AbortStartupException.class,
            () -> AppSecSystem.start(subService, sharedCommunicationObjects()));

    // then
    assertTrue(exception.getCause().toString().contains("/file/that/does/not/exist"));
  }

  @Test
  void systemShouldThrowAbortStartupExceptionWhenConfigFileIsNotValidJson(@TempDir Path tempDir)
      throws IOException {
    // given: 'a temporary file with invalid JSON content'
    Path path = tempDir.resolve("dd-trace-rules.json");
    Files.write(path, "{".getBytes(UTF_8)); // Invalid JSON - missing closing brace
    injectSysConfig(APPSEC_RULES_FILE, path.toString());

    // when: 'starting the AppSec system'
    AbortStartupException exception =
        assertThrows(
            AbortStartupException.class,
            () -> AppSecSystem.start(subService, sharedCommunicationObjects()));

    // then: 'an AbortStartupException should be thrown'
    assertInstanceOf(IOException.class, exception.getCause());
  }

  @Test
  @WithConfig(key = APPSEC_IP_ADDR_HEADER, value = "foo-bar")
  void honorsAppsecIpheader() {
    // unfortunately the way to test this is honored requires us to get into the weeds
    RequestContext requestContext = mock(RequestContext.class);
    TraceSegment traceSegment = mock(TraceSegment.class);
    AppSecRequestContext appSecReqCtx = mock(AppSecRequestContext.class);
    AgentSpan span = mock(AgentSpan.class);
    when(span.getTags()).thenReturn(TagMap.fromMap(singletonMap("http.client_ip", "1.1.1.1")));
    when(requestContext.<AppSecRequestContext>getData(APPSEC)).thenReturn(appSecReqCtx);
    when(requestContext.getTraceSegment()).thenReturn(traceSegment);
    when(transferCollectedEvents(appSecReqCtx)).thenReturn(singletonList(mock(AppSecEvent.class)));
    when(getRequestHeaders(appSecReqCtx))
        .thenReturn(singletonMap("foo-bar", singletonList("1.1.1.1")));
    when(getResponseHeaders(appSecReqCtx)).thenReturn(emptyMap());

    // when
    AppSecSystem.start(subService, sharedCommunicationObjects());
    requestEndedCallback().apply(requestContext, span);

    // then
    verify(span).getTags();
    verify(requestContext).getData(APPSEC);
    verify(requestContext).getTraceSegment();
    transferCollectedEvents(verify(appSecReqCtx));
    getRequestHeaders(verify(appSecReqCtx));
    getResponseHeaders(verify(appSecReqCtx));
    verify(span).setTag("actor.ip", "1.1.1.1");
  }

  @Test
  void whenNotStartedReturnsEmptyListForStartedModules() {
    // expect
    assertTrue(AppSecSystem.getStartedModulesInfo().isEmpty());
  }

  @Test
  void updatingConfigurationReplacesTheEventProducer() throws IOException {
    // when
    AppSecSystem.start(subService, sharedCommunicationObjects());
    EventProducerService initialEPS = AppSecSystem.currentEventProducer();

    // then
    ArgumentCaptor<ProductListener> asmListenerCaptor =
        ArgumentCaptor.forClass(ProductListener.class);
    verify(poller).addListener(eq(Product.ASM_DD), asmListenerCaptor.capture());
    ArgumentCaptor<ConfigurationEndListener> confEndListenerCaptor =
        ArgumentCaptor.forClass(ConfigurationEndListener.class);
    verify(poller).addConfigurationEndListener(confEndListenerCaptor.capture());

    // when
    asmListenerCaptor
        .getValue()
        .accept(
            mock(ConfigKey.class),
            readResource("appsec_system/asm_dd_config.json").getBytes(UTF_8),
            null);
    confEndListenerCaptor.getValue().onConfigurationEnd();

    // then
    assertNotSame(initialEPS, AppSecSystem.currentEventProducer());
  }

  @SuppressWarnings("unchecked")
  private BiFunction<RequestContext, IGSpanInfo, Flow<Void>> requestEndedCallback() {
    ArgumentCaptor<BiFunction<RequestContext, IGSpanInfo, Flow<Void>>> captor =
        ArgumentCaptor.forClass(BiFunction.class);
    verify(subService).registerCallback(eq(EVENTS.requestEnded()), captor.capture());
    return captor.getValue();
  }

  private SharedCommunicationObjects sharedCommunicationObjects() {
    SharedCommunicationObjects sco =
        new SharedCommunicationObjects() {
          @Override
          public ConfigurationPoller configurationPoller(Config config) {
            return poller;
          }
        };
    sco.agentHttpClient = mock(OkHttpClient.class);
    sco.monitoring = mock(Monitoring.class);
    sco.setFeaturesDiscovery(mock(DDAgentFeaturesDiscovery.class));
    return sco;
  }
}
