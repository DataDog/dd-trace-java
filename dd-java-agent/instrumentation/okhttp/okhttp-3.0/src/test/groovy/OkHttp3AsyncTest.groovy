import datadog.trace.bootstrap.instrumentation.api.AgentSpan
import datadog.appsec.api.blocking.BlockingException
import datadog.trace.agent.test.base.HttpClientTest
import datadog.trace.agent.test.naming.TestingGenericHttpNamingConventions
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.gateway.RequestContextSlot
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.internal.http.HttpMethod

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan
import static java.util.concurrent.TimeUnit.SECONDS

abstract class OkHttp3AsyncTest extends OkHttp3Test {
  @Override
  protected void configurePreAgent() {
    super.configurePreAgent()
    // a custom executor configured for context propagation, as an application can do
    injectSysConfig("trace.executors", OkHttp3AsyncTestWorkerExecutor.name)
  }

  @Override
  int doRequest(String method, URI uri, Map<String, String> headers, String body, Closure callback) {
    final contentType = headers.remove("Content-Type")
    def reqBody = HttpMethod.requiresRequestBody(method) ? RequestBody.create(MediaType.parse(contentType ?: "text/plain"), body) : null
    def request = new Request.Builder()
      .url(uri.toURL())
      .method(method, reqBody)
      .headers(Headers.of(headers))
      .build()

    AtomicReference<Response> responseRef = new AtomicReference()
    AtomicReference<Exception> exRef = new AtomicReference()
    def latch = new CountDownLatch(1)

    client.newCall(request).enqueue(new Callback() {
        void onResponse(Call call, Response response) {
          responseRef.set(response)
          callback?.call(response.body().byteStream())
          latch.countDown()
        }

        void onFailure(Call call, IOException e) {
          exRef.set(e)
          callback?.call(e)
          latch.countDown()
        }
      })
    latch.await(10, SECONDS)
    if (exRef.get() != null) {
      throw exRef.get()
    }
    return responseRef.get().code()
  }

  def "callbacks should carry context with error = #error" () {

    when:
    def captured = noopSpan()
    try {
      TraceUtils.runUnderTrace("parent", {
        doRequest(method, url, ["Datadog-Meta-Lang": "java"], "", { captured = AgentSpan.current() })
      })
    } catch (Exception e) {
      assert error == true
    }

    then:
    "parent".contentEquals(captured.getOperationName())

    where:
    url                                 | error
    server.address.resolve("/success")  | false
    new URI("http://240.0.0.1")         | true

    method = "GET"
  }

  // APPSEC-72004: a blocked async call must complete the user callback instead of hanging
  def "test appsec client async blocking for #path"() {
    given:
    // records the Throwables escaping AsyncCall, which would reach the UncaughtExceptionHandler
    def escaped = new CopyOnWriteArrayList<Throwable>()
    def executor = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, SECONDS, new SynchronousQueue<Runnable>()) {
        @Override
        protected void afterExecute(Runnable r, Throwable t) {
          if (t != null) {
            escaped.add(t)
          }
        }
      }
    def client = getClient().newBuilder().dispatcher(new Dispatcher(executor)).build()
    def request = new Request.Builder()
      .url(server.address.resolve(path).toURL())
      .headers(Headers.of(headers))
      .build()
    def responseRef = new AtomicReference<Response>()
    def failureRef = new AtomicReference<IOException>()
    def callbackCount = new AtomicInteger()
    // the span that is active in the callback: it must be the span that enqueued the call
    def callbackSpanId = new AtomicReference<Object>()
    def parentSpanId = null
    def latch = new CountDownLatch(1)

    when:
    def (ctx, completed) = runUnderAppSecTrace {
      final appSec = AgentSpan.current().requestContext.getData(RequestContextSlot.APPSEC) as HttpClientTest.IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      parentSpanId = AgentSpan.current().spanId
      client.newCall(request).enqueue(new Callback() {
          void onResponse(Call call, Response response) {
            callbackCount.incrementAndGet()
            responseRef.set(response)
            response.close()
            latch.countDown()
          }

          void onFailure(Call call, IOException e) {
            callbackCount.incrementAndGet()
            callbackSpanId.set(AgentSpan.current()?.spanId)
            failureRef.set(e)
            latch.countDown()
          }
        })
      return latch.await(5, SECONDS)
    }
    // waits for the AsyncCall to finish, so a late second callback or an escaped exception is seen
    executor.shutdown()
    def terminated = executor.awaitTermination(5, SECONDS)

    then:
    completed
    terminated
    callbackCount.get() == 1
    failureRef.get() instanceof IOException
    responseRef.get() == null
    callbackSpanId.get() == parentSpanId
    !escaped.any { it instanceof BlockingException }
    !redirect || ctx.responses[0].status == 302

    cleanup:
    executor.shutdownNow()

    where:
    path        | headers                                        | redirect
    '/json'     | [:]                                            | false
    '/redirect' | ['X-AppSec-Test': 'true', 'Location': '/json'] | true
  }

  // a non-ThreadPoolExecutor executor: the task scope comes from the Runnable instrumentation of
  // AsyncCall.run() (OkHttp 4.x), so the callback completed by the AppSec advice must still see it
  def "test appsec client async blocking keeps the parent span in the callback with a custom executor"() {
    given:
    def executor = new OkHttp3AsyncTestWorkerExecutor()
    def client = getClient().newBuilder().dispatcher(new Dispatcher(executor)).build()
    def request = new Request.Builder()
      .url(server.address.resolve('/json').toURL())
      .build()
    def failureRef = new AtomicReference<IOException>()
    def callbackSpanId = new AtomicReference<Object>()
    def parentSpanId = null
    def latch = new CountDownLatch(1)

    when:
    def completed = runUnderAppSecTrace {
      final appSec = AgentSpan.current().requestContext.getData(RequestContextSlot.APPSEC) as HttpClientTest.IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      parentSpanId = AgentSpan.current().spanId
      client.newCall(request).enqueue(new Callback() {
          void onResponse(Call call, Response response) {
            response.close()
            latch.countDown()
          }

          void onFailure(Call call, IOException e) {
            callbackSpanId.set(AgentSpan.current()?.spanId)
            failureRef.set(e)
            latch.countDown()
          }
        })
      return latch.await(5, SECONDS)
    }.v2

    then:
    completed
    failureRef.get() instanceof IOException
    callbackSpanId.get() == parentSpanId

    cleanup:
    executor.shutdownNow()
  }

  // with a same-thread executor the AsyncCall runs inside enqueue() on the caller thread, which can
  // be the server request thread: the exception must propagate out of enqueue() as without AppSec
  def "test appsec client async blocking with a same-thread executor"() {
    given:
    def executor = new AbstractExecutorService() {
        volatile boolean shutdown

        @Override
        void execute(Runnable command) {
          command.run()
        }

        @Override
        void shutdown() {
          shutdown = true
        }

        @Override
        List<Runnable> shutdownNow() {
          shutdown = true
          return []
        }

        @Override
        boolean isShutdown() {
          return shutdown
        }

        @Override
        boolean isTerminated() {
          return shutdown
        }

        @Override
        boolean awaitTermination(long timeout, TimeUnit unit) {
          return true
        }
      }
    def client = getClient().newBuilder().dispatcher(new Dispatcher(executor)).build()
    def request = new Request.Builder()
      .url(server.address.resolve('/json').toURL())
      .build()

    when:
    def thrown = runUnderAppSecTrace {
      final appSec = AgentSpan.current().requestContext.getData(RequestContextSlot.APPSEC) as HttpClientTest.IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      try {
        client.newCall(request).enqueue(new Callback() {
            void onResponse(Call call, Response response) {
              response.close()
            }

            void onFailure(Call call, IOException e) {
            }
          })
        return null
      } catch (final Throwable t) {
        return t
      }
    }.v2

    then:
    // OkHttp 3.14+/4.x executeOn() finishes the call a second time when the inline run throws, so
    // its own AssertionError replaces the BlockingException; both abort the caller as before
    thrown instanceof BlockingException ||
      (thrown instanceof AssertionError && thrown.message == "Call wasn't in-flight!")
  }

  // a thread that enqueued a call and runs it later, after enqueue() returned (for example a
  // dispatcher worker that enqueued a chained call from a callback), must still complete it
  def "test appsec client async blocking of a call run later by its enqueue thread"() {
    given:
    // queues the tasks so that the test thread runs them after enqueue() returned
    def tasks = new ArrayDeque<Runnable>()
    def executor = new AbstractExecutorService() {
        volatile boolean shutdown

        @Override
        void execute(Runnable command) {
          tasks.add(command)
        }

        @Override
        void shutdown() {
          shutdown = true
        }

        @Override
        List<Runnable> shutdownNow() {
          shutdown = true
          return []
        }

        @Override
        boolean isShutdown() {
          return shutdown
        }

        @Override
        boolean isTerminated() {
          return shutdown
        }

        @Override
        boolean awaitTermination(long timeout, TimeUnit unit) {
          return true
        }
      }
    def client = getClient().newBuilder().dispatcher(new Dispatcher(executor)).build()
    def request = new Request.Builder()
      .url(server.address.resolve('/json').toURL())
      .build()
    def responseRef = new AtomicReference<Response>()
    def failureRef = new AtomicReference<IOException>()
    def callbackCount = new AtomicInteger()
    def escaped = []

    when:
    def queued = runUnderAppSecTrace {
      final appSec = AgentSpan.current().requestContext.getData(RequestContextSlot.APPSEC) as HttpClientTest.IGCallbacks.Context
      appSec.blockRequestUrlSuffix = '/json'
      client.newCall(request).enqueue(new Callback() {
          void onResponse(Call call, Response response) {
            callbackCount.incrementAndGet()
            responseRef.set(response)
            response.close()
          }

          void onFailure(Call call, IOException e) {
            callbackCount.incrementAndGet()
            failureRef.set(e)
          }
        })
      def count = tasks.size()
      Runnable task
      while ((task = tasks.poll()) != null) {
        try {
          task.run()
        } catch (final Throwable t) {
          escaped.add(t)
        }
      }
      return count
    }.v2

    then:
    queued == 1
    callbackCount.get() == 1
    failureRef.get() instanceof IOException
    responseRef.get() == null
    !escaped.any { it instanceof BlockingException }
  }
}


class OkHttp3AsyncV0ForkedTest extends OkHttp3AsyncTest {

  @Override
  int version() {
    return 0
  }

  @Override
  String service() {
    return null
  }

  @Override
  String operation() {
    return "okhttp.request"
  }
}

class OkHttp3AsyncV1ForkedTest extends OkHttp3AsyncTest implements TestingGenericHttpNamingConventions.ClientV1 {
}

/** An executor that is not a ThreadPoolExecutor: one pre-started worker thread takes the tasks from a queue. */
class OkHttp3AsyncTestWorkerExecutor extends AbstractExecutorService {
  private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>()
  private final Thread worker
  private volatile boolean down

  OkHttp3AsyncTestWorkerExecutor() {
    worker = new Thread({
      try {
        while (true) {
          queue.take().run()
        }
      } catch (InterruptedException ignored) {
        // shut down
      }
    } as Runnable, 'okhttp-test-worker')
    worker.daemon = true
    worker.start()
  }

  @Override
  void execute(Runnable command) {
    queue.put(command)
  }

  @Override
  void shutdown() {
    down = true
    worker.interrupt()
  }

  @Override
  List<Runnable> shutdownNow() {
    shutdown()
    return []
  }

  @Override
  boolean isShutdown() {
    return down
  }

  @Override
  boolean isTerminated() {
    return down
  }

  @Override
  boolean awaitTermination(long timeout, TimeUnit unit) {
    worker.join(unit.toMillis(timeout))
    return !worker.alive
  }
}
