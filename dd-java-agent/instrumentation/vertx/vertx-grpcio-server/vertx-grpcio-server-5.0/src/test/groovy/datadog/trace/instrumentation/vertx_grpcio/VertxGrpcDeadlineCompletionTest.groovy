// This test shares the instrumentation package to access DeadlineCompletion.
@SuppressWarnings('PackageName')
package datadog.trace.instrumentation.vertx_grpcio

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan

import datadog.trace.agent.test.InstrumentationSpecification
import io.grpc.Context
import io.grpc.Deadline
import io.grpc.Status

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * A deadline can expire after cancellation starts or an explicit close arrives, but before the
 * span is published. The HTTP/2 expiry test cannot reliably force that ordering. A fake clock
 * lets these cases verify that the span keeps the outcome of the earlier event.
 */
class VertxGrpcDeadlineCompletionTest extends InstrumentationSpecification {
  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    // The shared interceptor reads the ignored methods when it first loads.
    injectSysConfig("dd.trace.grpc.ignored.inbound.methods", "example.Greeter/IgnoreInbound")
    injectSysConfig("dd.trace.grpc.ignored.outbound.methods", "example.Greeter/Ignore")
  }

  def "preserves #event when the deadline expires before span completion"() {
    given:
    def scheduler = Executors.newSingleThreadScheduledExecutor()
    def ticker = new TestTicker()
    def context = Context.current().withDeadline(Deadline.after(1, TimeUnit.HOURS, ticker), scheduler)
    def span = startSpan("grpc-server", "grpc.server")
    def completion = new VertxGrpcTracingServerInterceptor.DeadlineCompletion(span, context)

    when:
    if (closeStatus == null) {
      completion.onCancel()
    } else {
      completion.onClose(closeStatus)
    }
    ticker.expire()
    context.cancel(new TimeoutException("deadline crossed before completion"))

    then:
    TEST_WRITER.empty

    when:
    completion.finish(null, null)

    then:
    TEST_WRITER.waitForTracesMax(1, 5)
    TEST_WRITER.size() == 1
    TEST_WRITER[0].size() == 1
    def reported = TEST_WRITER[0][0]
    reported.finished
    !reported.error
    reported.getTag("grpc.status.code")?.toString() == closeStatus?.code?.name()
    reported.getTag("rpc.grpc.status_code") == closeStatus?.code?.value()
    reported.getTag("canceled") == canceled

    cleanup:
    context?.cancel(null)
    if (scheduler != null) {
      scheduler.shutdownNow()
      assert scheduler.awaitTermination(5, TimeUnit.SECONDS)
    }

    where:
    event               | closeStatus | canceled
    "cancellation"      | null        | true
    "explicit OK close" | Status.OK   | null
  }

  def "reads cancellation cause without holding the completion monitor"() {
    given:
    def context = Mock(Context)
    def span = startSpan("grpc-server", "grpc.server")
    def completion = new VertxGrpcTracingServerInterceptor.DeadlineCompletion(span, context)

    when:
    completion.onCancel()
    completion.finish(null, null)

    then:
    2 * context.cancellationCause() >> {
      assert !Thread.holdsLock(completion)
      null
    }

    cleanup:
    // Finish even if the lock-order assertion fails in onCancel.
    span.finish()
  }

  private static final class TestTicker extends Deadline.Ticker {
    private long nanos

    @Override
    long nanoTime() {
      nanos
    }

    void expire() {
      nanos = TimeUnit.HOURS.toNanos(2)
    }
  }
}
