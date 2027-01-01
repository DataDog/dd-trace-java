package rx;

import static datadog.context.Context.isCaptureEnabled;
import java.util.concurrent.TimeUnit;
import rx.functions.Action0;
import rx.subscriptions.Subscriptions;

/**
 * Records capture at the scheduling boundary without starting a background thread.
 */
public class SuppressionTestWorker extends Scheduler.Worker {
  private boolean captureEnabled = true;

  public boolean captureEnabled() {
    return captureEnabled;
  }

  @Override
  public Subscription schedule(Action0 action) {
    captureEnabled = isCaptureEnabled();
    return Subscriptions.empty();
  }

  @Override
  public Subscription schedule(Action0 action, long delay, TimeUnit unit) {
    return schedule(action);
  }

  @Override
  public void unsubscribe() {}

  @Override
  public boolean isUnsubscribed() {
    return false;
  }
}
