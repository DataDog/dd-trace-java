package okhttp3.internal.connection;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.EventListener;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.internal.http.CallServerInterceptor;
import okhttp3.internal.http.RealInterceptorChain;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PatchConnectInterceptorTest {
  private MockWebServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = new MockWebServer();
  }

  @AfterEach
  void tearDown() throws IOException {
    server.shutdown();
  }

  @Test
  void mayUseHttp2ChecksSchemeAndClientProtocols() {
    OkHttpClient defaultClient = new OkHttpClient();
    OkHttpClient http1OnlyClient =
        new OkHttpClient.Builder().protocols(singletonList(Protocol.HTTP_1_1)).build();
    OkHttpClient h2PriorKnowledgeClient =
        new OkHttpClient.Builder().protocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE)).build();

    Request httpsRequest = new Request.Builder().url("https://example.com/").build();
    Request httpRequest = new Request.Builder().url("http://example.com/").build();

    assertTrue(PatchConnectInterceptor.mayUseHttp2(defaultClient, httpsRequest));
    assertFalse(PatchConnectInterceptor.mayUseHttp2(defaultClient, httpRequest));

    assertFalse(PatchConnectInterceptor.mayUseHttp2(http1OnlyClient, httpsRequest));
    assertFalse(PatchConnectInterceptor.mayUseHttp2(http1OnlyClient, httpRequest));

    assertFalse(PatchConnectInterceptor.mayUseHttp2(h2PriorKnowledgeClient, httpsRequest));
    assertTrue(PatchConnectInterceptor.mayUseHttp2(h2PriorKnowledgeClient, httpRequest));
  }

  @Test
  void nonDaemonCallerOpensHttp2ConnectionOnDaemonThreadAndCreatesDaemonReader() throws Exception {
    server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
    server.enqueue(new MockResponse().setBody("ok"));
    server.start();

    AtomicReference<Thread> connectThreadRef = new AtomicReference<>();
    AtomicReference<ClassLoader> connectTcclRef = new AtomicReference<>();
    ConnectionPool pool = new ConnectionPool(5, 5, TimeUnit.MINUTES);
    OkHttpClient client =
        new OkHttpClient.Builder()
            .protocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
            .connectionPool(pool)
            .eventListener(
                new EventListener() {
                  @Override
                  public void connectStart(
                      Call call, java.net.InetSocketAddress address, java.net.Proxy proxy) {
                    Thread current = Thread.currentThread();
                    connectThreadRef.set(current);
                    connectTcclRef.set(current.getContextClassLoader());
                  }
                })
            .build();

    try {
      AtomicReference<Response> responseRef = new AtomicReference<>();
      AtomicReference<Throwable> errorRef = new AtomicReference<>();
      Thread nonDaemonCaller =
          new Thread(
              () -> {
                try {
                  responseRef.set(executeWithPatchedConnect(client, server.url("/h2").toString()));
                } catch (Throwable t) {
                  errorRef.set(t);
                }
              },
              "non-daemon-caller");
      nonDaemonCaller.setDaemon(false);
      nonDaemonCaller.start();
      nonDaemonCaller.join(10_000);

      assertNull(errorRef.get());
      Response response = responseRef.get();
      assertNotNull(response);
      try {
        assertEquals(Protocol.H2_PRIOR_KNOWLEDGE, response.protocol());
        assertEquals("ok", response.body().string());
      } finally {
        response.close();
      }

      Thread connectThread = connectThreadRef.get();
      assertNotNull(connectThread);
      assertTrue(connectThread.isDaemon(), "connect must run on a daemon thread");
      assertEquals("OkHttp Connect", connectThread.getName());
      assertNull(connectTcclRef.get(), "connect thread should clear context ClassLoader");

      // The HTTP/2 reader thread spawned by Http2Connection.start() must inherit daemon=true.
      Thread readerThread = findReaderThread(server.getHostName());
      assertNotNull(readerThread, "expected HTTP/2 reader thread for " + server.getHostName());
      assertTrue(readerThread.isDaemon(), "HTTP/2 reader thread must be a daemon thread");
    } finally {
      pool.evictAll();
    }
  }

  @Test
  void daemonCallerConnectsDirectlyWithoutThreadHop() throws Exception {
    server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
    server.enqueue(new MockResponse().setBody("ok"));
    server.start();

    AtomicReference<Thread> connectThreadRef = new AtomicReference<>();
    ConnectionPool pool = new ConnectionPool(5, 5, TimeUnit.MINUTES);
    OkHttpClient client =
        new OkHttpClient.Builder()
            .protocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
            .connectionPool(pool)
            .eventListener(
                new EventListener() {
                  @Override
                  public void connectStart(
                      Call call, java.net.InetSocketAddress address, java.net.Proxy proxy) {
                    connectThreadRef.set(Thread.currentThread());
                  }
                })
            .build();

    try {
      AtomicReference<Throwable> errorRef = new AtomicReference<>();
      AtomicReference<Response> responseRef = new AtomicReference<>();
      Thread daemonCaller =
          new Thread(
              () -> {
                try {
                  responseRef.set(executeWithPatchedConnect(client, server.url("/h2").toString()));
                } catch (Throwable t) {
                  errorRef.set(t);
                }
              },
              "daemon-caller");
      daemonCaller.setDaemon(true);
      daemonCaller.start();
      daemonCaller.join(10_000);

      assertNull(errorRef.get());
      assertNotNull(responseRef.get());
      responseRef.get().close();
      assertSame(daemonCaller, connectThreadRef.get());
    } finally {
      pool.evictAll();
    }
  }

  @Test
  void http11NonDaemonCallerConnectsDirectlyWithoutThreadHop() throws Exception {
    server.enqueue(new MockResponse().setBody("ok"));
    server.start();

    AtomicReference<Thread> connectThreadRef = new AtomicReference<>();
    ConnectionPool pool = new ConnectionPool(5, 5, TimeUnit.MINUTES);
    OkHttpClient client =
        new OkHttpClient.Builder()
            .connectionPool(pool)
            .eventListener(
                new EventListener() {
                  @Override
                  public void connectStart(
                      Call call, java.net.InetSocketAddress address, java.net.Proxy proxy) {
                    connectThreadRef.set(Thread.currentThread());
                  }
                })
            .build();

    try {
      AtomicReference<Throwable> errorRef = new AtomicReference<>();
      AtomicReference<Response> responseRef = new AtomicReference<>();
      Thread nonDaemonCaller =
          new Thread(
              () -> {
                try {
                  responseRef.set(
                      executeWithPatchedConnect(client, server.url("/http11").toString()));
                } catch (Throwable t) {
                  errorRef.set(t);
                }
              },
              "non-daemon-http11");
      nonDaemonCaller.setDaemon(false);
      nonDaemonCaller.start();
      nonDaemonCaller.join(10_000);

      assertNull(errorRef.get());
      assertNotNull(responseRef.get());
      responseRef.get().close();
      assertSame(nonDaemonCaller, connectThreadRef.get());
    } finally {
      pool.evictAll();
    }
  }

  @Test
  void preservesRouteExceptionFromDaemonConnectThread() throws Exception {
    server.start();
    int closedPort = server.getPort();
    server.shutdown();

    OkHttpClient client =
        new OkHttpClient.Builder()
            .protocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
            .connectTimeout(2, TimeUnit.SECONDS)
            .build();

    assertThrows(
        RouteException.class,
        () -> executeWithPatchedConnect(client, "http://127.0.0.1:" + closedPort + "/fail"));
  }

  @Test
  void preservesInterruptStatusOnNonDaemonCaller() throws Exception {
    server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
    server.enqueue(new MockResponse().setBody("ok"));
    server.start();

    ConnectionPool pool = new ConnectionPool(5, 5, TimeUnit.MINUTES);
    OkHttpClient client =
        new OkHttpClient.Builder()
            .protocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE))
            .connectionPool(pool)
            .build();

    try {
      AtomicReference<Boolean> interruptPreservedAfterConnect = new AtomicReference<>();
      AtomicReference<Throwable> errorRef = new AtomicReference<>();
      CountDownLatch done = new CountDownLatch(1);
      Thread caller =
          new Thread(
              () -> {
                Thread.currentThread().interrupt();
                try (Response response =
                    executeWithPatchedConnect(
                        client,
                        server.url("/int").toString(),
                        chain -> {
                          // Check before CallServerInterceptor consumes the interrupt flag.
                          interruptPreservedAfterConnect.set(Thread.interrupted());
                          return chain.proceed(chain.request());
                        })) {
                  assertEquals(Protocol.H2_PRIOR_KNOWLEDGE, response.protocol());
                } catch (Throwable t) {
                  errorRef.set(t);
                } finally {
                  Thread.interrupted(); // clear before thread exit
                  done.countDown();
                }
              },
              "interrupted-caller");
      caller.setDaemon(false);
      caller.start();
      assertTrue(done.await(10, TimeUnit.SECONDS));

      assertNull(errorRef.get());
      assertEquals(Boolean.TRUE, interruptPreservedAfterConnect.get());
    } finally {
      pool.evictAll();
    }
  }

  private static Response executeWithPatchedConnect(OkHttpClient client, String url)
      throws IOException {
    return executeWithPatchedConnect(client, url, null);
  }

  private static Response executeWithPatchedConnect(
      OkHttpClient client, String url, Interceptor afterConnect) throws IOException {
    Request request = new Request.Builder().url(url).build();
    Call call = client.newCall(request);
    EventListener eventListener = client.eventListenerFactory().create(call);
    okhttp3.Address address =
        new okhttp3.Address(
            request.url().host(),
            request.url().port(),
            client.dns(),
            client.socketFactory(),
            null,
            null,
            null,
            client.proxyAuthenticator(),
            client.proxy(),
            client.protocols(),
            client.connectionSpecs(),
            client.proxySelector());
    StreamAllocation streamAllocation =
        new StreamAllocation(client.connectionPool(), address, call, eventListener, null);

    List<Interceptor> interceptors = new ArrayList<>();
    interceptors.add(new PatchConnectInterceptor(client));
    if (afterConnect != null) {
      interceptors.add(afterConnect);
    }
    interceptors.add(new CallServerInterceptor(false));
    RealInterceptorChain chain =
        new RealInterceptorChain(
            interceptors,
            streamAllocation,
            null,
            null,
            0,
            request,
            call,
            eventListener,
            client.connectTimeoutMillis(),
            client.readTimeoutMillis(),
            client.writeTimeoutMillis());
    return chain.proceed(request);
  }

  private static Thread findReaderThread(String host) throws InterruptedException {
    String expectedName = "OkHttp " + host;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      for (Thread thread : Thread.getAllStackTraces().keySet()) {
        if (expectedName.equals(thread.getName()) && thread.isAlive()) {
          return thread;
        }
      }
      Thread.sleep(20);
    }
    return null;
  }
}
