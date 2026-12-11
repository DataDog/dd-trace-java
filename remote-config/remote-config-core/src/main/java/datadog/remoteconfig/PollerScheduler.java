package datadog.remoteconfig;

import datadog.trace.api.remoteconfig.RemoteConfigConfig;
import datadog.trace.util.AgentTaskScheduler;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Handles scheduling scheme for polling configuration */
@SuppressFBWarnings("AT_NONATOMIC_64BIT_PRIMITIVE")
class PollerScheduler {
  private static final Logger LOGGER = LoggerFactory.getLogger(PollerScheduler.class);

  private final long initialPollInterval;
  private long currentPollInterval;
  private final DefaultConfigurationPoller poller;
  private final AgentTaskScheduler taskScheduler;
  private volatile AgentTaskScheduler.Scheduled<ConfigurationPoller> scheduled;

  public PollerScheduler(
      RemoteConfigConfig remoteConfig,
      DefaultConfigurationPoller poller,
      AgentTaskScheduler taskScheduler) {
    // TODO add a jitter to avoid herd issue
    this.initialPollInterval = (long) (remoteConfig.pollIntervalSeconds() * 1000);
    this.poller = poller;
    this.taskScheduler = taskScheduler;
  }

  void start() {
    currentPollInterval = initialPollInterval;
    reschedule();
  }

  void stop() {
    AgentTaskScheduler.Scheduled<ConfigurationPoller> localScheduled = this.scheduled;
    if (localScheduled != null) {
      localScheduled.cancel();
    }
  }

  long getInitialPollInterval() {
    return initialPollInterval;
  }

  void reschedule(long newInterval) {
    if (currentPollInterval != newInterval) {
      LOGGER.debug("Setting polling interval to {}ms, and rescheduling", newInterval);
      currentPollInterval = newInterval;
      reschedule();
    }
  }

  private void reschedule() {
    AgentTaskScheduler.Scheduled<ConfigurationPoller> localScheduled = this.scheduled;
    long initialDelay = currentPollInterval;
    if (localScheduled != null) {
      localScheduled.cancel();
    } else {
      initialDelay = 0;
    }
    this.scheduled =
        taskScheduler.scheduleAtFixedRate(
            poller::poll, poller, initialDelay, currentPollInterval, TimeUnit.MILLISECONDS);
  }
}
