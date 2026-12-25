package com.datadog.featureflag;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.remoteconfig.Capabilities;
import datadog.remoteconfig.ConfigurationDeserializer;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.PollingRateHinter;
import datadog.remoteconfig.Product;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

class RemoteConfigServiceImplTest {
  private static final byte[] DOCUMENT = "{\"flags\":{}}".getBytes(UTF_8);

  @Test
  @SuppressWarnings("unchecked")
  void subscriptionRegistersTheProductWithARawDeserializer() throws Exception {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);

    service.subscribe(content -> {});
    service.subscribe(content -> {});

    verify(poller).addCapabilities(Capabilities.CAPABILITY_FFE_FLAG_CONFIGURATION_RULES);
    final ArgumentCaptor<ConfigurationDeserializer<byte[]>> deserializer =
        ArgumentCaptor.forClass(ConfigurationDeserializer.class);
    verify(poller).addListener(eq(Product.FFE_FLAGS), deserializer.capture(), eq(service));
    verify(poller).start();
    assertArrayEquals(DOCUMENT, deserializer.getValue().deserialize(DOCUMENT));
  }

  @Test
  void forwardsDocumentsAndRemovalsToAllSubscribers() {
    final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    final List<byte[]> first = new ArrayList<>();
    final List<byte[]> second = new ArrayList<>();
    service.subscribe(first::add);
    service.subscribe(second::add);

    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));
    service.accept("key", null, mock(PollingRateHinter.class));

    assertEquals(2, first.size());
    assertArrayEquals(DOCUMENT, first.get(0));
    assertNull(first.get(1));
    assertEquals(2, second.size());
  }

  @Test
  void reportsRejectedDocumentsOnceEverySubscriberIsNotified() {
    final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    final IllegalArgumentException rejection = new IllegalArgumentException("malformed");
    final IllegalStateException otherRejection = new IllegalStateException("malformed too");
    final List<byte[]> received = new ArrayList<>();
    service.subscribe(content -> {
      throw rejection;
    });
    service.subscribe(received::add);
    service.subscribe(content -> {
      throw otherRejection;
    });

    final IllegalArgumentException reported =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.accept("key", DOCUMENT, mock(PollingRateHinter.class)));

    assertSame(rejection, reported);
    assertArrayEquals(new Throwable[] {otherRejection}, reported.getSuppressed());
    assertEquals(1, received.size());
    assertArrayEquals(DOCUMENT, received.get(0));
  }

  @Test
  void lateSubscribersRejectingTheCurrentDocumentStaySubscribed() throws Exception {
    final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));
    final List<byte[]> received = new ArrayList<>();

    final AutoCloseable subscription =
        service.subscribe(content -> {
          if (content != null) {
            throw new IllegalArgumentException("malformed");
          }
          received.add(null);
        });
    service.accept("key", null, mock(PollingRateHinter.class));
    subscription.close();

    assertEquals(1, received.size());
    assertNull(received.get(0));
  }

  @Test
  @SuppressWarnings("unchecked")
  void requestsADocumentReceivedBeforeAnySubscriberAgainWhenRejected() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);
    service.start();
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));

    service.subscribe(content -> {
      throw new IllegalArgumentException("malformed");
    });
    service.subscribe(content -> {
      throw new IllegalArgumentException("malformed");
    });

    verify(poller, times(1)).removeListeners(Product.FFE_FLAGS);
    verify(poller, times(2))
        .addListener(eq(Product.FFE_FLAGS), any(ConfigurationDeserializer.class), eq(service));
  }

  @Test
  void keepsADocumentReceivedBeforeAnySubscriberWhenAccepted() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);
    service.start();
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));

    service.subscribe(content -> {});

    verify(poller, never()).removeListeners(any());
  }

  @Test
  void doesNotRequestAgainADocumentAlreadyRejectedOnDelivery() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);
    service.subscribe(content -> {
      throw new IllegalArgumentException("malformed");
    });
    assertThrows(
        IllegalArgumentException.class,
        () -> service.accept("key", DOCUMENT, mock(PollingRateHinter.class)));

    service.subscribe(content -> {
      throw new IllegalArgumentException("malformed");
    });

    verify(poller, never()).removeListeners(any());
  }

  @Test
  void replaysTheCurrentDocumentToLateSubscribers() {
    final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    service.subscribe(content -> {});
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));

    final List<byte[]> late = new ArrayList<>();
    service.subscribe(late::add);

    assertEquals(1, late.size());
    assertArrayEquals(DOCUMENT, late.get(0));
  }

  @Test
  void concurrentRemovalIsDeliveredAfterTheInitialReplay() throws Exception {
    final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    service.accept("key", DOCUMENT, null);
    final List<byte[]> received = new CopyOnWriteArrayList<>();
    final CountDownLatch replayStarted = new CountDownLatch(1);
    final CountDownLatch finishReplay = new CountDownLatch(1);
    final CountDownLatch removalStarted = new CountDownLatch(1);
    final ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      final Future<AutoCloseable> subscription =
          executor.submit(() ->
              service.subscribe(content -> {
                if (content != null) {
                  replayStarted.countDown();
                  try {
                    assertTrue(finishReplay.await(5, SECONDS));
                  } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                  }
                }
                received.add(content);
              }));
      assertTrue(replayStarted.await(5, SECONDS));
      final Future<?> removal =
          executor.submit(() -> {
            removalStarted.countDown();
            service.accept("key", null, null);
          });
      assertTrue(removalStarted.await(5, SECONDS));
      assertThrows(TimeoutException.class, () -> removal.get(100, MILLISECONDS));

      finishReplay.countDown();
      removal.get(5, SECONDS);
      subscription.get(5, SECONDS).close();

      assertEquals(2, received.size());
      assertArrayEquals(DOCUMENT, received.get(0));
      assertNull(received.get(1));
    } finally {
      finishReplay.countDown();
      executor.shutdownNow();
      service.close();
    }
  }

  @Test
  void startRegistersTheProductOnceBeforeAnySubscription() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);

    service.start();
    service.start();
    service.subscribe(content -> {});

    verify(poller, times(1)).addCapabilities(Capabilities.CAPABILITY_FFE_FLAG_CONFIGURATION_RULES);
    verify(poller, times(1)).start();
  }

  @Test
  void unsubscribedSubscribersStopReceivingDocuments() throws Exception {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);
    final List<byte[]> received = new ArrayList<>();
    final AutoCloseable subscription = service.subscribe(received::add);

    subscription.close();
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));

    assertEquals(0, received.size());
    verify(poller, never()).removeListeners(any());
  }

  @Test
  void closeUnregistersTheProductAndDropsSubscribers() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);
    final List<byte[]> received = new ArrayList<>();
    service.subscribe(received::add);

    service.close();
    service.close();
    service.accept("key", DOCUMENT, mock(PollingRateHinter.class));

    verify(poller, times(1))
        .removeCapabilities(Capabilities.CAPABILITY_FFE_FLAG_CONFIGURATION_RULES);
    verify(poller, times(1)).removeListeners(Product.FFE_FLAGS);
    verify(poller, times(1)).stop();
    assertEquals(0, received.size());
  }

  @Test
  void restartsBalancePollerReferences() {
    final ConfigurationPoller poller = mock(ConfigurationPoller.class);
    final RemoteConfigServiceImpl service = new RemoteConfigServiceImpl(poller);

    service.start();
    service.close();
    service.subscribe(content -> {});
    service.close();

    verify(poller, times(2)).start();
    verify(poller, times(2)).stop();
  }

  /**
   * A configuration moving between keys, as Remote Configuration does when it changes targeting.
   */
  @Nested
  class KeyReplacement {
    private final byte[] invalid = "invalid".getBytes(UTF_8);
    private final RemoteConfigServiceImpl service =
        new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));

    /** What the subscriber was told, in order: documents, or {@code null} to clear the flags. */
    private final List<String> received = new ArrayList<>();

    @BeforeEach
    void subscribe() {
      service.subscribe(this::receive);
    }

    private void receive(final byte[] content) {
      if (content == invalid) {
        throw new IllegalArgumentException("malformed");
      }
      received.add(content == null ? null : new String(content, UTF_8));
    }

    private void deliver(final String key, final String document) {
      service.accept(key, document.getBytes(UTF_8), null);
    }

    private void reject(final String key) {
      assertThrows(IllegalArgumentException.class, () -> service.accept(key, invalid, null));
    }

    private void remove(final String key) {
      service.accept(key, null, null);
    }

    private List<String> replayed() throws Exception {
      final List<String> replayed = new ArrayList<>();
      service.subscribe(content -> replayed.add(new String(content, UTF_8))).close();
      return replayed;
    }

    @Test
    void repeatedReplacementsNeverClearTheFlags() throws Exception {
      final List<String> expected = new ArrayList<>();
      deliver("a", "from a");
      expected.add("from a");
      for (int i = 0; i < 10; i++) {
        final String next = i % 2 == 0 ? "b" : "a";
        // The poller delivers changes before removals.
        deliver(next, "from " + next);
        remove(i % 2 == 0 ? "a" : "b");
        expected.add("from " + next);
      }

      assertEquals(expected, received);
      assertEquals(singletonList("from a"), replayed());
    }

    @Test
    void removalBeforeTheReplacementEndsWithTheReplacement() throws Exception {
      deliver("a", "from a");
      remove("a");
      deliver("b", "from b");

      assertEquals(asList("from a", null, "from b"), received);
      assertEquals(singletonList("from b"), replayed());
    }

    @Test
    void removingAKeyNotInUseChangesNothing() throws Exception {
      deliver("a", "from a");
      remove("never delivered");

      assertEquals(singletonList("from a"), received);
      assertEquals(singletonList("from a"), replayed());
    }

    @Test
    void removingTheKeyInUseClearsTheFlagsOnce() throws Exception {
      deliver("a", "from a");
      deliver("b", "from b");
      remove("a");
      remove("b");
      remove("b");

      assertEquals(asList("from a", "from b", null), received);
      assertEquals(emptyList(), replayed());
    }

    @Test
    void rejectedReplacementKeepsTheLastDocumentUntilItIsRemoved() throws Exception {
      deliver("a", "from a");
      reject("b");
      remove("a");

      assertEquals(singletonList("from a"), received);
      assertEquals(singletonList("from a"), replayed());

      remove("b");

      assertEquals(asList("from a", null), received);
      assertEquals(emptyList(), replayed());
    }

    @Test
    void secondRejectedReplacementKeepsTheLastDocument() {
      deliver("a", "from a");
      reject("b");
      remove("a");
      reject("c");
      remove("b");

      assertEquals(singletonList("from a"), received);

      remove("c");

      assertEquals(asList("from a", null), received);
    }

    @Test
    void correctedReplacementIsApplied() {
      deliver("a", "from a");
      reject("b");
      remove("a");
      deliver("b", "from b");
      remove("b");

      assertEquals(asList("from a", "from b", null), received);
    }

    @Test
    void rejectedUpdateOfTheKeyInUseKeepsItUntilItIsRemoved() {
      deliver("a", "from a");
      reject("a");

      assertEquals(singletonList("from a"), received);

      remove("a");

      assertEquals(asList("from a", null), received);
    }

    @Test
    void documentAcceptedByOneSubscriberIsInUse() throws Exception {
      final List<byte[]> lenient = new ArrayList<>();
      service.subscribe(lenient::add);
      deliver("a", "from a");
      reject("b");
      assertEquals(singletonList("invalid"), replayed());
      remove("a");
      remove("b");

      assertEquals(3, lenient.size());
      assertSame(invalid, lenient.get(1));
      assertNull(lenient.get(2));
      assertEquals(asList("from a", null), received);
    }

    @Test
    void closeForgetsTheKeys() throws Exception {
      deliver("a", "from a");
      reject("b");
      service.close();

      assertEquals(emptyList(), replayed());

      subscribe();
      deliver("c", "from c");
      remove("c");

      assertEquals(asList("from a", "from c", null), received);
    }

    @Test
    void removingARejectedKeyKeepsTheDocumentInUse() throws Exception {
      deliver("a", "from a");
      reject("b");
      remove("b");

      assertEquals(singletonList("from a"), received);
      assertEquals(singletonList("from a"), replayed());
    }

    @Test
    void subscriberAddedDuringARejectedDeliveryGetsTheDocumentInUse() {
      final RemoteConfigServiceImpl shared =
          new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
      shared.subscribe(content -> {
        if (content == invalid) {
          shared.subscribe(this::receive);
          throw new IllegalArgumentException("malformed");
        }
      });
      shared.accept("a", "from a".getBytes(UTF_8), null);

      assertThrows(IllegalArgumentException.class, () -> shared.accept("b", invalid, null));

      assertEquals(singletonList("from a"), received);
    }

    @Test
    void documentAcceptedByASubscriberAddedDuringItsDeliveryIsInUse() {
      final RemoteConfigServiceImpl shared =
          new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
      final List<byte[]> lenient = new ArrayList<>();
      shared.subscribe(content -> {
        if (content == invalid) {
          shared.subscribe(lenient::add);
          throw new IllegalArgumentException("malformed");
        }
      });
      shared.accept("a", "from a".getBytes(UTF_8), null);

      assertThrows(IllegalArgumentException.class, () -> shared.accept("b", invalid, null));
      shared.accept("a", null, null);

      assertEquals(singletonList(invalid), lenient);

      shared.accept("b", null, null);

      assertEquals(asList(invalid, null), lenient);
    }

    @Test
    void subscriberAddedDuringADeliveryGetsTheNewDocument() {
      final RemoteConfigServiceImpl shared =
          new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
      final byte[] replacement = "from b".getBytes(UTF_8);
      shared.subscribe(content -> {
        if (content == replacement) {
          shared.subscribe(this::receive);
        }
      });
      shared.accept("a", "from a".getBytes(UTF_8), null);
      shared.accept("b", replacement, null);

      assertEquals(singletonList("from b"), received);
    }

    @Test
    void requestingTheDocumentsAgainForgetsTheKeyInUse() {
      final ConfigurationPoller poller = mock(ConfigurationPoller.class);
      final RemoteConfigServiceImpl shared = new RemoteConfigServiceImpl(poller);
      shared.accept("a", invalid, null);
      // The poller applies another key just before it forgets every key.
      doAnswer(
              invocation -> {
                shared.accept("b", "from b".getBytes(UTF_8), null);
                return null;
              })
          .when(poller)
          .removeListeners(Product.FFE_FLAGS);
      shared.subscribe(this::receive);
      assertThrows(IllegalArgumentException.class, () -> shared.accept("c", invalid, null));
      shared.accept("c", null, null);

      assertEquals(asList("from b", null), received);
    }

    @Test
    void requestingTheDocumentsAgainForgetsTheRejectedKeys() throws Exception {
      final RemoteConfigServiceImpl shared =
          new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
      final AutoCloseable first = shared.subscribe(this::receive);
      assertThrows(IllegalArgumentException.class, () -> shared.accept("a", invalid, null));
      first.close();
      shared.accept("b", invalid, null);
      // Rejecting a document no subscriber had validated makes the poller forget every key, so it
      // never reports the removal of the ones that are gone by its next response.
      shared.subscribe(this::receive);
      shared.accept("c", "from c".getBytes(UTF_8), null);
      shared.accept("c", null, null);

      assertEquals(asList("from c", null), received);
    }
  }

  @Nested
  class Diagnostics {
    private final Logger logger = (Logger) LoggerFactory.getLogger(RemoteConfigServiceImpl.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;
    private RemoteConfigServiceImpl service;

    @BeforeEach
    void captureLogs() {
      previousLevel = logger.getLevel();
      logger.setLevel(Level.DEBUG);
      appender.start();
      logger.addAppender(appender);
      service = new RemoteConfigServiceImpl(mock(ConfigurationPoller.class));
    }

    @AfterEach
    void restoreLogging() {
      logger.detachAppender(appender);
      appender.stop();
      logger.setLevel(previousLevel);
    }

    @Test
    void reportsLifecycle() {
      service.start();
      service.close();

      assertLogged("starting remote_config configuration source");
      assertLogged("remote_config configuration source stopped");
    }

    @Test
    void reportsReceivedConfiguration() {
      service.accept("config", DOCUMENT, mock(PollingRateHinter.class));

      assertLogged("configuration received: key=config, bytes=" + DOCUMENT.length);
    }

    @Test
    void reportsRemovedConfiguration() {
      service.accept("config", null, mock(PollingRateHinter.class));

      assertLogged("configuration removed: key=config");
    }

    @Test
    void reportsTheDocumentOnlyOnceItIsDelivered() {
      final AtomicBoolean loggedBeforeDelivery = new AtomicBoolean(true);
      service.subscribe(content ->
          loggedBeforeDelivery.set(
              appender.list.stream()
                  .anyMatch(e -> e.getFormattedMessage().contains("configuration received"))));

      service.accept("config", DOCUMENT, mock(PollingRateHinter.class));

      assertFalse(loggedBeforeDelivery.get(), "The log must not delay the delivery");
      assertLogged("configuration received: key=config, bytes=" + DOCUMENT.length);
    }

    private void assertLogged(final String text) {
      assertTrue(
          appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains(text)),
          "Missing log: " + text);
    }
  }
}
