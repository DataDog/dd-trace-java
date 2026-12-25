package com.datadog.featureflag;

import static datadog.remoteconfig.Capabilities.CAPABILITY_FFE_FLAG_CONFIGURATION_RULES;
import static datadog.remoteconfig.Product.FFE_FLAGS;

import datadog.remoteconfig.ConfigurationChangesTypedListener;
import datadog.remoteconfig.ConfigurationPoller;
import datadog.remoteconfig.PollingRateHinter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forwards the raw Feature Flags Remote Configuration documents to the SDK subscribers. The SDK
 * owns the document format, so the agent does not parse it.
 *
 * <p>Each Remote Configuration key delivers a complete document and only one is in use: the last
 * one accepted. Remote Configuration can move a client to another key, delivering the new document
 * before removing the old key, so a removal only counts for the key in use.
 */
public class RemoteConfigServiceImpl implements ConfigurationChangesTypedListener<byte[]> {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteConfigServiceImpl.class);

  private final ConfigurationPoller configurationPoller;
  private final List<Consumer<byte[]>> subscribers = new CopyOnWriteArrayList<>();

  /** The document in use. Guarded by the subscribers lock. */
  @Nullable private byte[] current;

  /**
   * The key of the document in use, or {@code null} once Remote Configuration removed it. Guarded
   * by the subscribers lock.
   */
  @Nullable private String currentKey;

  /**
   * The assigned keys whose latest document was rejected. While there is one, the document in use
   * outlives the removal of its key. Guarded by the subscribers lock.
   */
  private final Set<String> rejectedKeys = new HashSet<>();

  /**
   * Whether the current document was received before any subscriber, so the poller acknowledged it
   * without validation. Guarded by the subscribers lock.
   */
  private boolean unvalidated;

  /**
   * Whether a subscriber added during the delivery in progress accepted its document. Guarded by
   * the subscribers lock.
   */
  private boolean acceptedOnReplay;

  private boolean started;

  public RemoteConfigServiceImpl(final ConfigurationPoller configurationPoller) {
    this.configurationPoller = configurationPoller;
  }

  /**
   * Registers the Feature Flags product. Registering at agent startup lets the first Remote
   * Configuration poll ask for it.
   */
  public synchronized void start() {
    if (this.started) {
      return;
    }
    this.started = true;
    LOGGER.debug("Feature Flagging starting remote_config configuration source");
    this.configurationPoller.addCapabilities(CAPABILITY_FFE_FLAG_CONFIGURATION_RULES);
    listen();
    this.configurationPoller.start();
  }

  private void listen() {
    // Listen as serialized event to prevent depending on the deserializer from agent
    this.configurationPoller.addListener(FFE_FLAGS, content -> content, this);
  }

  /**
   * Subscribes to the configuration documents.
   *
   * @param subscriber the subscriber, receiving the current document if any.
   * @return the handle to close to unsubscribe.
   */
  public AutoCloseable subscribe(final Consumer<byte[]> subscriber) {
    start();
    boolean requestAgain = false;
    // Keep registration and replay atomic with notification snapshots.
    synchronized (this.subscribers) {
      this.subscribers.add(subscriber);
      final byte[] document = this.current;
      if (document != null) {
        try {
          subscriber.accept(document);
          this.acceptedOnReplay = true;
        } catch (final RuntimeException e) {
          // A rejection of a document received with subscribers is already reported.
          requestAgain = this.unvalidated;
          LOGGER.debug("Feature Flags configuration subscriber rejected the current document", e);
        }
        this.unvalidated = false;
      }
    }
    if (requestAgain) {
      requestAgain();
    }
    return () -> this.subscribers.remove(subscriber);
  }

  /**
   * Makes the poller deliver the current document again, so it reports the rejection of a document
   * acknowledged before any subscriber validated it. Registering the product again drops its cached
   * documents. Runs outside the subscribers lock, as the poller notifies under its own lock.
   */
  private synchronized void requestAgain() {
    if (!this.started) {
      return;
    }
    LOGGER.debug("Requesting the rejected Feature Flags configuration again to report it");
    this.configurationPoller.removeListeners(FFE_FLAGS);
    synchronized (this.subscribers) {
      // The poller forgot its keys, so it never reports the removal of those already gone.
      this.currentKey = null;
      this.rejectedKeys.clear();
    }
    listen();
  }

  /**
   * Unregisters the Feature Flags product, releases the poller started by {@link #start()} and
   * drops the subscribers.
   */
  public synchronized void close() {
    if (!this.started) {
      return;
    }
    this.started = false;
    LOGGER.debug("Feature Flagging remote_config configuration source stopped");
    this.configurationPoller.removeCapabilities(CAPABILITY_FFE_FLAG_CONFIGURATION_RULES);
    this.configurationPoller.removeListeners(FFE_FLAGS);
    this.configurationPoller.stop();
    synchronized (this.subscribers) {
      this.subscribers.clear();
      this.current = null;
      this.currentKey = null;
      this.rejectedKeys.clear();
      this.unvalidated = false;
    }
  }

  /**
   * Applies the delivery or the removal of a configuration document.
   *
   * @param configKey the Remote Configuration key.
   * @param content the raw document, or {@code null} when the configuration is removed.
   * @param pollingRateHinter the polling rate hinter.
   * @throws RuntimeException the first subscriber failure, once every subscriber is notified, so
   *     the poller reports the document as not applied.
   */
  @Override
  public void accept(
      final String configKey,
      @Nullable final byte[] content,
      final PollingRateHinter pollingRateHinter) {
    if (content == null) {
      remove(configKey);
    } else {
      deliver(configKey, content);
    }
  }

  private void deliver(final String configKey, final byte[] content) {
    final List<Consumer<byte[]>> notified;
    final byte[] previous;
    final String previousKey;
    synchronized (this.subscribers) {
      previous = this.current;
      previousKey = this.currentKey;
      // Set before the delivery, so a concurrent subscriber does not miss the document.
      this.current = content;
      this.currentKey = configKey;
      this.rejectedKeys.remove(configKey);
      this.unvalidated = this.subscribers.isEmpty();
      this.acceptedOnReplay = false;
      notified = new ArrayList<>(this.subscribers);
    }
    final List<RuntimeException> failures = new ArrayList<>();
    final boolean accepted = notifySubscribers(notified, content, failures);
    if (!failures.isEmpty() && !accepted) {
      synchronized (this.subscribers) {
        // Only close() can have changed the document in use, as the poller serializes deliveries.
        // A subscriber added during the delivery counts too: it already uses the document.
        if (this.current == content && !this.acceptedOnReplay) {
          this.current = previous;
          this.currentKey = previousKey;
          this.rejectedKeys.add(configKey);
          restoreForSubscribersAddedDuring(notified);
        }
      }
    }
    // Logged last: a diagnostic must not get in the way of the delivery.
    LOGGER.debug(
        "Feature Flagging remote_config configuration received: key={}, bytes={}",
        configKey,
        content.length);
    throwFirst(failures);
  }

  /** Subscribers added during a delivery that ends up rejected received the rejected document. */
  private void restoreForSubscribersAddedDuring(final List<Consumer<byte[]>> notified) {
    for (final Consumer<byte[]> subscriber : this.subscribers) {
      if (!notified.contains(subscriber)) {
        try {
          subscriber.accept(this.current);
        } catch (final RuntimeException e) {
          LOGGER.debug("Feature Flags configuration subscriber rejected the restored document", e);
        }
      }
    }
  }

  private void remove(final String configKey) {
    List<Consumer<byte[]>> notified = null;
    final boolean kept;
    synchronized (this.subscribers) {
      this.rejectedKeys.remove(configKey);
      if (configKey.equals(this.currentKey)) {
        this.currentKey = null;
      }
      if (this.current != null && this.currentKey == null && this.rejectedKeys.isEmpty()) {
        this.current = null;
        this.unvalidated = false;
        notified = new ArrayList<>(this.subscribers);
      }
      kept = this.current != null && this.currentKey == null;
    }
    final List<RuntimeException> failures = new ArrayList<>();
    if (notified != null) {
      notifySubscribers(notified, null, failures);
    }
    LOGGER.debug(
        "Feature Flagging remote_config configuration removed: key={}, flags cleared={}, last valid flags kept for a rejected key={}",
        configKey,
        notified != null,
        kept);
    throwFirst(failures);
  }

  /**
   * @return whether at least one subscriber accepted the content.
   */
  private static boolean notifySubscribers(
      final List<Consumer<byte[]>> subscribers,
      @Nullable final byte[] content,
      final List<RuntimeException> failures) {
    boolean accepted = false;
    for (final Consumer<byte[]> subscriber : subscribers) {
      try {
        subscriber.accept(content);
        accepted = true;
      } catch (final RuntimeException e) {
        failures.add(e);
      }
    }
    return accepted;
  }

  private static void throwFirst(final List<RuntimeException> failures) {
    if (failures.isEmpty()) {
      return;
    }
    final RuntimeException first = failures.get(0);
    for (int i = 1; i < failures.size(); i++) {
      first.addSuppressed(failures.get(i));
    }
    throw first;
  }
}
