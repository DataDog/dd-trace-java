package datadog.trace.common.metrics;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import datadog.common.queue.MessagePassingBlockingQueue;
import datadog.common.queue.Queues;
import datadog.trace.common.metrics.SignalItem.ReportSignal;
import datadog.trace.common.metrics.SignalItem.StopSignal;
import datadog.trace.core.monitor.HealthMetrics;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

class AggregatorTest {

  private static Aggregator newAggregator(MessagePassingBlockingQueue<InboxItem> inbox) {
    return new Aggregator(
        mock(MetricWriter.class),
        inbox,
        16,
        10,
        SECONDS,
        HealthMetrics.NO_OP,
        AdditionalTagsSchema.EMPTY,
        null);
  }

  private static void awaitParkedOnInbox(
      Thread thread, MessagePassingBlockingQueue<InboxItem> inbox) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2000;
    while (System.currentTimeMillis() < deadline && LockSupport.getBlocker(thread) != inbox) {
      Thread.sleep(10);
    }
    assertSame(inbox, LockSupport.getBlocker(thread));
  }

  @Test
  void parksOnInboxWhenIdleAndStopsCleanlyOnStopSignal() throws Exception {
    MessagePassingBlockingQueue<InboxItem> inbox = Queues.mpscBlockingConsumerArrayQueue(16);
    Thread worker = new Thread(newAggregator(inbox), "test-aggregator-stop");
    worker.start();
    try {
      awaitParkedOnInbox(worker, inbox);

      ReportSignal report = new ReportSignal();
      assertTrue(inbox.offer(report));
      assertTrue(report.future.get(2, SECONDS));

      awaitParkedOnInbox(worker, inbox);

      assertTrue(inbox.offer(StopSignal.STOP));
      worker.join(2000);
      assertFalse(worker.isAlive());
    } finally {
      worker.interrupt();
      worker.join(2000);
    }
  }

  @Test
  void exitsCleanlyWhenInterruptedWhileParked() throws Exception {
    MessagePassingBlockingQueue<InboxItem> inbox = Queues.mpscBlockingConsumerArrayQueue(16);
    Thread worker = new Thread(newAggregator(inbox), "test-aggregator-interrupt");
    worker.start();
    try {
      awaitParkedOnInbox(worker, inbox);
      worker.interrupt();
      worker.join(2000);
      assertFalse(worker.isAlive());
    } finally {
      worker.interrupt();
      worker.join(2000);
    }
  }

  @Test
  void ignoresTrailingReportSignalQueuedBehindStop() throws Exception {
    MessagePassingBlockingQueue<InboxItem> inbox = Queues.mpscBlockingConsumerArrayQueue(16);
    ReportSignal trailingReport = new ReportSignal();
    assertTrue(inbox.offer(StopSignal.STOP));
    assertTrue(inbox.offer(trailingReport));

    Thread worker = new Thread(newAggregator(inbox), "test-aggregator-trailing-signal");
    worker.start();
    try {
      worker.join(2000);
      assertFalse(worker.isAlive());
      assertFalse(trailingReport.future.get(2, SECONDS));
    } finally {
      worker.interrupt();
      worker.join(2000);
    }
  }
}
