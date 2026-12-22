package datadog.trace.api.appsec;

import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Commits AppSec blocking responses and reports the blocks that cannot be applied. */
public final class AppSecBlockingHelper {

  private static final Logger log = LoggerFactory.getLogger(AppSecBlockingHelper.class);

  private AppSecBlockingHelper() {}

  /**
   * Tries to commit the blocking response. If the request has no {@link BlockResponseFunction}, or
   * the commit returns false, the block is reported through {@link
   * AppSecContext#reportBlockFailure()}. An error while reporting a missing {@link
   * BlockResponseFunction} is only logged, so the caller can always continue with the block.
   *
   * @return the result of the commit, or false if there is no {@link BlockResponseFunction}
   */
  public static boolean tryCommitOrReportFailure(
      RequestContext ctx, Flow.Action.RequestBlockingAction action) {
    BlockResponseFunction brf = ctx.getBlockResponseFunction();
    if (brf != null) {
      // This overload already reports a commit that returns false.
      return brf.tryCommitBlockingResponse(ctx, action);
    }
    try {
      Object appSecCtx = ctx.getData(RequestContextSlot.APPSEC);
      if (appSecCtx instanceof AppSecContext) {
        ((AppSecContext) appSecCtx).reportBlockFailure();
      }
    } catch (RuntimeException e) {
      // Reporting is best effort: it must never prevent the caller from blocking.
      log.debug("Failed to report block failure", e);
    }
    return false;
  }
}
