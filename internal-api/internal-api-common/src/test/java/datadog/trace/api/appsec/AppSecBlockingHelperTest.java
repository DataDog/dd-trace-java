package datadog.trace.api.appsec;

import static datadog.trace.api.appsec.AppSecBlockingHelper.tryCommitOrReportFailure;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.appsec.api.blocking.BlockingContentType;
import datadog.trace.api.gateway.BlockResponseFunction;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.instrumentation.api.ClientIpAddressData;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class AppSecBlockingHelperTest {

  private static final Flow.Action.RequestBlockingAction RBA =
      new Flow.Action.RequestBlockingAction(403, BlockingContentType.AUTO);

  @Test
  void reportsOneBlockFailureWithoutBlockResponseFunction() {
    TestAppSecContext appSecCtx = new TestAppSecContext();

    assertFalse(tryCommitOrReportFailure(new TestRequestContext(appSecCtx, null), RBA));

    assertEquals(1, appSecCtx.blockFailures);
  }

  @Test
  void reportsOneBlockFailureWhenCommitReturnsFalse() {
    TestAppSecContext appSecCtx = new TestAppSecContext();
    TestBlockResponseFunction brf = new TestBlockResponseFunction(false);

    assertFalse(tryCommitOrReportFailure(new TestRequestContext(appSecCtx, brf), RBA));

    assertEquals(1, brf.invocations);
    assertEquals(1, appSecCtx.blockFailures);
  }

  @Test
  void reportsOneBlockFailureWhenCommitThrows() {
    TestAppSecContext appSecCtx = new TestAppSecContext();
    BlockResponseFunction brf =
        (segment, statusCode, templateType, extraHeaders, securityResponseId) -> {
          throw new IllegalStateException("commit");
        };

    assertFalse(tryCommitOrReportFailure(new TestRequestContext(appSecCtx, brf), RBA));

    assertEquals(1, appSecCtx.blockFailures);
  }

  @Test
  void reportsNoBlockFailureWhenCommitSucceeds() {
    TestAppSecContext appSecCtx = new TestAppSecContext();
    TestBlockResponseFunction brf = new TestBlockResponseFunction(true);

    assertTrue(tryCommitOrReportFailure(new TestRequestContext(appSecCtx, brf), RBA));

    assertEquals(1, brf.invocations);
    assertEquals(0, appSecCtx.blockFailures);
  }

  @Test
  void returnsFalseWithoutAppSecData() {
    assertFalse(tryCommitOrReportFailure(new TestRequestContext(null, null), RBA));
  }

  @Test
  void returnsFalseWhenAppSecDataIsNotAnAppSecContext() {
    assertFalse(tryCommitOrReportFailure(new TestRequestContext("other", null), RBA));
  }

  @Test
  void returnsFalseWhenReportingThrows() {
    TestAppSecContext appSecCtx =
        new TestAppSecContext() {
          @Override
          public void reportBlockFailure() {
            super.reportBlockFailure();
            throw new IllegalStateException("reporting");
          }
        };

    assertFalse(tryCommitOrReportFailure(new TestRequestContext(appSecCtx, null), RBA));

    assertEquals(1, appSecCtx.blockFailures);
  }

  /** Implements only the abstract method, so the default overloads run for real. */
  private static final class TestBlockResponseFunction implements BlockResponseFunction {
    private final boolean committed;
    private int invocations;

    private TestBlockResponseFunction(boolean committed) {
      this.committed = committed;
    }

    @Override
    public boolean tryCommitBlockingResponse(
        TraceSegment segment,
        int statusCode,
        BlockingContentType templateType,
        Map<String, String> extraHeaders,
        String securityResponseId) {
      invocations++;
      assertSame(TraceSegment.NoOp.INSTANCE, segment);
      assertEquals(RBA.getStatusCode(), statusCode);
      return committed;
    }
  }

  private static class TestAppSecContext implements AppSecContext {
    int blockFailures;

    @Override
    public boolean isManuallyKept() {
      return false;
    }

    @Override
    public void reportBlockFailure() {
      blockFailures++;
    }
  }

  private static final class TestRequestContext implements RequestContext {
    private final Object appSecData;
    private final BlockResponseFunction brf;

    private TestRequestContext(Object appSecData, BlockResponseFunction brf) {
      this.appSecData = appSecData;
      this.brf = brf;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getData(RequestContextSlot slot) {
      return slot == RequestContextSlot.APPSEC ? (T) appSecData : null;
    }

    @Override
    public TraceSegment getTraceSegment() {
      return TraceSegment.NoOp.INSTANCE;
    }

    @Override
    public void setBlockResponseFunction(BlockResponseFunction blockResponseFunction) {}

    @Override
    public BlockResponseFunction getBlockResponseFunction() {
      return brf;
    }

    @Override
    public <T> T getOrCreateMetaStructTop(String key, Function<String, T> defaultValue) {
      return null;
    }

    @Override
    public void setClientIpAddressData(ClientIpAddressData clientIpAddressData) {}

    @Override
    public ClientIpAddressData getClientIpAddressData() {
      return null;
    }

    @Override
    public void close() {}
  }
}
