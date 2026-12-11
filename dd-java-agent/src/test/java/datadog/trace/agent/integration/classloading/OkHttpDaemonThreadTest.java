package datadog.trace.agent.integration.classloading;

import static datadog.trace.agent.test.IntegrationTestUtils.getAgentClassLoader;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import okhttp3.Protocol;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class OkHttpDaemonThreadTest {
  @Test
  @Timeout(30)
  void shadedHttp2ReaderIsDaemon() throws Exception {
    assertFalse(Thread.currentThread().isDaemon(), "The caller must be a non-daemon thread");
    Set<Thread> existingThreads = Thread.getAllStackTraces().keySet();
    try (MockWebServer server = new MockWebServer()) {
      server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
      server.enqueue(new MockResponse().setBody("ok"));
      server.start();

      // Exercise the packaged client: communication's test classpath bypasses shadowing.
      ClassLoader loader = getAgentClassLoader();
      Class<?> clientClass = loader.loadClass("datadog.okhttp3.OkHttpClient");
      Class<?> builderClass = loader.loadClass("datadog.okhttp3.OkHttpClient$Builder");
      Object builder = builderClass.getConstructor().newInstance();
      Object protocol =
          loader.loadClass("datadog.okhttp3.Protocol").getField("H2_PRIOR_KNOWLEDGE").get(null);
      builderClass.getMethod("protocols", List.class).invoke(builder, singletonList(protocol));
      Object client = builderClass.getMethod("build").invoke(builder);
      Object pool = clientClass.getMethod("connectionPool").invoke(client);
      try {
        Class<?> requestBuilderClass = loader.loadClass("datadog.okhttp3.Request$Builder");
        Object requestBuilder = requestBuilderClass.getConstructor().newInstance();
        requestBuilderClass
            .getMethod("url", String.class)
            .invoke(requestBuilder, server.url("/").toString());
        Object request = requestBuilderClass.getMethod("build").invoke(requestBuilder);
        Object call =
            clientClass
                .getMethod("newCall", loader.loadClass("datadog.okhttp3.Request"))
                .invoke(client, request);
        try (Closeable response =
            (Closeable)
                loader.loadClass("datadog.okhttp3.Call").getMethod("execute").invoke(call)) {
          assertEquals(200, response.getClass().getMethod("code").invoke(response));
          Object body = response.getClass().getMethod("body").invoke(response);
          assertEquals(
              "ok",
              loader.loadClass("datadog.okhttp3.ResponseBody").getMethod("string").invoke(body));
        }
        assertEquals(
            1,
            pool.getClass().getMethod("idleConnectionCount").invoke(pool),
            "Expected one idle HTTP/2 connection");
        List<Thread> readers =
            Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> !existingThreads.contains(thread))
                .filter(thread -> thread.getName().equals("OkHttp " + server.getHostName()))
                .filter(thread ->
                    Arrays.stream(thread.getStackTrace())
                        .anyMatch(frame ->
                            frame.getClassName().startsWith("datadog.okhttp3.internal.http2.")))
                .collect(Collectors.toList());
        assertFalse(
            readers.isEmpty(), "Expected a live HTTP/2 reader on the idle pooled connection");
        for (Thread reader : readers) {
          assertTrue(reader.isDaemon(), reader.getName() + " must not prevent JVM exit");
        }
      } finally {
        pool.getClass().getMethod("evictAll").invoke(pool);
      }
    }
  }
}
