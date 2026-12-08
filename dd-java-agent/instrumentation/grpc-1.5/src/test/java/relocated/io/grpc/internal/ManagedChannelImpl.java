package relocated.io.grpc.internal;

import static datadog.context.Context.isCaptureEnabled;

public class ManagedChannelImpl {
  public boolean rescheduleIdleTimer() {
    return isCaptureEnabled();
  }

  public boolean ordinaryMethod() {
    return isCaptureEnabled();
  }
}
