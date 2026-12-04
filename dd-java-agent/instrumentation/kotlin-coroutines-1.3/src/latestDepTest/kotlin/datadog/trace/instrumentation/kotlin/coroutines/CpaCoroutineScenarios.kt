package datadog.trace.instrumentation.kotlin.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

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

  /** A launched coroutine awaits the deferred; the root joins it. */
  @JvmStatic
  fun launchedAwaitDeferredCompletedBy(
    dispatcher: CoroutineDispatcher,
    executor: Executor,
    completer: Runnable,
    resumed: Runnable
  ) {
    runBlocking<Unit> {
      val deferred = CompletableDeferred<Long>()
      executor.execute {
        completer.run()
        deferred.complete(1L)
      }
      launch(dispatcher) {
        deferred.await()
        resumed.run()
      }
        .join()
    }
  }

  /** The thread is not instrumented, so it runs no task of the trace. */
  @JvmStatic
  fun awaitDeferredCompletedByPlainThread(millis: Long) {
    runBlocking<Unit> {
      val deferred = CompletableDeferred<Long>()
      Thread {
        Thread.sleep(millis)
        deferred.complete(1L)
      }
        .start()
      deferred.await()
    }
  }

  /** Awaiting a child that runs on another dispatcher; the child suspends before it completes. */
  @JvmStatic
  fun awaitChild(dispatcher: CoroutineDispatcher, body: Runnable) {
    runBlocking<Unit> {
      async(dispatcher) {
        delay(30)
        body.run()
      }
        .await()
    }
  }

  /** The coroutine resumes its own continuation: no other task is involved. */
  @JvmStatic
  fun selfResume() {
    runBlocking<Unit> { suspendCancellableCoroutine<Unit> { it.resumeWith(Result.success(Unit)) } }
  }

  /** The scope's body ends at once; the caller resumes when the last child completes. */
  @JvmStatic
  fun scopeWithChild(dispatcher: CoroutineDispatcher, body: Runnable) {
    runBlocking<Unit> { coroutineScope { launch(dispatcher) { body.run() } } }
  }

  /** The launched coroutine runs on the runBlocking loop; its timer resumes it on the root's thread. */
  @JvmStatic
  fun launchDelay(body: Runnable) {
    runBlocking<Unit> {
      launch {
        delay(50)
        body.run()
      }
    }
  }

  /** As [launchDelay], with a timeout around the delay: its handle is another timer of the loop. */
  @JvmStatic
  fun launchDelayInTimeout(body: Runnable) {
    runBlocking<Unit> {
      launch {
        withTimeout(5000) {
          delay(50)
          body.run()
        }
      }
    }
  }

  /**
   * A timeout handle that the runBlocking loop fires (what a timeout builds on) resumes the launched
   * coroutine on the root's thread.
   */
  @OptIn(InternalCoroutinesApi::class)
  @JvmStatic
  fun launchTimeoutHandle(body: Runnable) {
    runBlocking<Unit> {
      launch {
        suspendCancellableCoroutine<Unit> { cont ->
          val delay = cont.context[ContinuationInterceptor] as Delay
          delay.invokeOnTimeout(50, Runnable { cont.resume(Unit) }, cont.context)
        }
        body.run()
      }
    }
  }

  /** A launched coroutine on the runBlocking loop awaits a deferred that a pool task completes. */
  @JvmStatic
  fun launchOnLoopAwaitDeferredCompletedBy(
    executor: Executor,
    completer: Runnable,
    resumed: Runnable
  ) {
    runBlocking<Unit> {
      val deferred = CompletableDeferred<Long>()
      executor.execute {
        completer.run()
        deferred.complete(1L)
      }
      launch {
        deferred.await()
        resumed.run()
      }
    }
  }
}
