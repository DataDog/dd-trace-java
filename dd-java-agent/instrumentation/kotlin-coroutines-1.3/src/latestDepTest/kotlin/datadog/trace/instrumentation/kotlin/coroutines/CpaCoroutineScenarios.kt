package datadog.trace.instrumentation.kotlin.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import kotlin.coroutines.CoroutineContext

/** Coroutine shapes of the CPA tests; the Java tests pass the bodies that record their task. */
object CpaCoroutineScenarios {
  @JvmStatic
  fun runBlockingBody(body: Runnable) {
    runBlocking<Unit> { body.run() }
  }

  @JvmStatic
  fun asyncAwait(dispatcher: CoroutineDispatcher, body: Runnable) {
    runBlocking<Unit> { async(dispatcher) { body.run() }.await() }
  }

  @JvmStatic
  fun launchJoin(dispatcher: CoroutineDispatcher, body: Runnable) {
    runBlocking<Unit> { launch(dispatcher) { body.run() }.join() }
  }

  /** The launched coroutine suspends in delay, so its second part resumes on another thread. */
  @JvmStatic
  fun launchSuspendResume(dispatcher: CoroutineDispatcher, before: Runnable, after: Runnable) {
    runBlocking<Unit> {
      launch(dispatcher) {
        before.run()
        delay(20)
        after.run()
      }
        .join()
    }
  }

  @JvmStatic
  fun withContextBody(context: CoroutineContext, body: Runnable) {
    runBlocking<Unit> { withContext(context) { body.run() } }
  }

  @JvmStatic
  fun coroutineScopeBody(body: Runnable) {
    runBlocking<Unit> { coroutineScope { body.run() } }
  }

  @JvmStatic
  fun nestedAsync(dispatcher: CoroutineDispatcher, outer: Runnable, inner: Runnable) {
    runBlocking<Unit> {
      async(dispatcher) {
        outer.run()
        async(dispatcher) { inner.run() }.await()
      }
        .await()
    }
  }

  /** The body that awaits (the runBlocking body) is resumed by whoever completes the deferred. */
  @JvmStatic
  fun awaitDeferredCompletedBy(executor: Executor, completer: Runnable) {
    runBlocking<Unit> {
      val deferred = CompletableDeferred<Long>()
      executor.execute {
        completer.run()
        deferred.complete(1L)
      }
      deferred.await()
    }
  }
}
