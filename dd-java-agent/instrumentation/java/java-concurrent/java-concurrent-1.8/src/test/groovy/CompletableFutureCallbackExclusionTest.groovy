import datadog.trace.bootstrap.instrumentation.api.AgentSpan
import completablefuture.CallbackExclusionTestInstrumentation.ExcludedBinary
import completablefuture.CallbackExclusionTestInstrumentation.UnlistedBinarySubclass
import completablefuture.CallbackExclusionTestInstrumentation.UnlistedBinarySibling
import completablefuture.CallbackExclusionTestInstrumentation.Excluded
import completablefuture.CallbackExclusionTestInstrumentation.UnlistedSibling
import completablefuture.CallbackExclusionTestInstrumentation.UnlistedSubclass
import datadog.environment.JavaVirtualMachine
import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.scopediag.ScopeDiagnostics

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.BiConsumer

import static completablefuture.CallbackExclusionTestInstrumentation.register
import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace

class CompletableFutureCallbackExclusionTest extends InstrumentationSpecification {
  def "pending #operation captures exactly #expected for #kind"() {
    setup:
    def source = new CompletableFuture()
    def other = new CompletableFuture()
    def binaryKinds = [(Excluded): ExcludedBinary, (UnlistedSubclass): UnlistedBinarySubclass,
      (UnlistedSibling): UnlistedBinarySibling]
    def callback = (operation in ["handle", "combine"] ? binaryKinds[kind] : kind).newInstance()

    when:
    runUnderTrace("registration") {
      try {
        int before = ScopeDiagnostics.report().records().size()
        if (operation in ["exceptionallyCompose", "exceptionallyComposeAsync"]) {
          // Call Java 12 APIs dynamically to keep the Java helper compatible with Java 8.
          source."$operation"(callback)
        } else {
          register(operation, source, other, callback)
        }
        assert ScopeDiagnostics.report().records().size() - before == expected
      } finally {
        source.complete("value")
        other.complete("other")
      }
    }

    then:
    TEST_WRITER.waitForTraces(1)
    TEST_WRITER.size() == 1

    where:
    [operation, kind] << [
      [
        "apply",
        "accept",
        "run",
        "complete",
        "handle",
        "exception",
        "compose",
        "combine",
        "bothAccept",
        "bothRun",
        "eitherApply",
        "eitherAccept",
        "eitherRun"
      ] + (JavaVirtualMachine.isJavaVersionAtLeast(12)
      ? ["exceptionallyCompose", "exceptionallyComposeAsync"] : []),
      [Excluded, UnlistedSubclass, UnlistedSibling]
    ].combinations()
    expected = kind in [Excluded, UnlistedSubclass] ? 0 : 1
  }

  def "callbackless #relay captures exactly once"() {
    setup:
    def source = new CompletableFuture()
    def other = new CompletableFuture()

    when:
    runUnderTrace("registration") {
      try {
        int before = ScopeDiagnostics.report().records().size()
        if (relay == "unary") {
          CompletableFuture.completedFuture("ready").thenCompose { source }
        } else if (relay == "either") {
          CompletableFuture.anyOf(source, other)
        } else {
          CompletableFuture.allOf(source, other)
        }
        assert ScopeDiagnostics.report().records().size() - before == expected
      } finally {
        source.complete("value")
        other.complete("other")
      }
    }

    then:
    TEST_WRITER.waitForTraces(1)
    TEST_WRITER.size() == 1

    where:
    relay << ["unary", "binary", "either"]
    expected = relay == "either" && JavaVirtualMachine.isJavaVersionAtLeast(9) ? 0 : 1
  }

  def "#kind callback preserves downstream context on #outcome async=#async"() {
    setup:
    def source = new CompletableFuture()
    def callback = kind.newInstance()
    callback.fail = outcome == "callback failure"
    def queued = new ArrayDeque<Runnable>()
    Executor executor = { Runnable task -> queued.add(task) } as Executor
    def registrationSpan
    def applicationSpan
    def workerSpan
    def downstreamSpan
    CompletableFuture dependent
    CompletableFuture downstream
    if (outcome == "completed failure") {
      source.completeExceptionally(new IllegalArgumentException("source failure"))
    } else if (outcome == "completed") {
      source.complete("value")
    }

    when:
    runUnderTrace("registration") {
      registrationSpan = AgentSpan.current()
      dependent = async ? source.whenCompleteAsync(callback, executor) : source.whenComplete(callback)
    }
    runUnderTrace("application") {
      applicationSpan = AgentSpan.current()
      downstream = dependent.whenComplete({ value, error ->
        runUnderTrace("downstream") { downstreamSpan = AgentSpan.current() }
      } as BiConsumer)
    }
    runUnderTrace("worker") {
      workerSpan = AgentSpan.current()
      if (outcome == "failure") {
        source.completeExceptionally(new IllegalArgumentException("source failure"))
      } else if (outcome == "cancel") {
        source.cancel(false)
      } else {
        source.complete("value")
      }
      while (!queued.isEmpty()) {
        queued.remove().run()
      }
      assert AgentSpan.current() == workerSpan
    }

    then:
    downstream.done
    dependent.completedExceptionally == (outcome in ["failure", "cancel", "callback failure", "completed failure"])
    callback.calls == 1
    callback.active == (outcome.startsWith("completed") && !async || kind != Excluded ? registrationSpan : workerSpan)
    downstreamSpan.parentId == applicationSpan.spanId
    AgentSpan.current() == null
    TEST_WRITER.waitForTraces(3)
    TEST_WRITER.collectMany { it }.size() == 4

    cleanup:
    source.complete("cleanup")
    while (!queued.isEmpty()) {
      queued.remove().run()
    }

    where:
    [kind, outcome, async] << [
      [Excluded, UnlistedSibling],
      ["success", "failure", "cancel", "completed", "completed failure", "callback failure"],
      [false, true]
    ].combinations()
  }
}
