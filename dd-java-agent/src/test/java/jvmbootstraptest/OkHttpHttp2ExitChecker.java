package jvmbootstraptest;

import static datadog.trace.agent.test.IntegrationTestUtils.getAgentClassLoader;

import java.io.Closeable;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Helper run in a forked JVM with {@code -javaagent} to verify that the agent's shaded OkHttp
 * client creates a daemon HTTP/2 reader thread and allows the JVM to exit immediately even when an
 * HTTP/2 connection stays idle in the default 5-minute connection pool.
 */
public class OkHttpHttp2ExitChecker {
  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      throw new IllegalArgumentException("Expected <url> <host>");
    }
    String url = args[0];
    String host = args[1];

    if (Thread.currentThread().isDaemon()) {
      throw new AssertionError("Expected non-daemon main thread");
    }

    ClassLoader agentCl = getAgentClassLoader();

    // Verify ConnectInterceptor was replaced by PatchConnectInterceptor in the agent jar.
    try {
      agentCl.loadClass("datadog.okhttp3.internal.connection.ConnectInterceptor");
      throw new AssertionError("Unpatched ConnectInterceptor should be excluded from agent jar");
    } catch (ClassNotFoundException expected) {
      // expected
    }
    agentCl.loadClass("datadog.okhttp3.internal.connection.PatchConnectInterceptor");

    // Execute an HTTP/2 request via the agent's shaded OkHttpClient on the non-daemon main thread.
    Class<?> clientBuilderClass = agentCl.loadClass("datadog.okhttp3.OkHttpClient$Builder");
    Class<?> protocolClass = agentCl.loadClass("datadog.okhttp3.Protocol");
    Object h2PriorKnowledge = protocolClass.getField("H2_PRIOR_KNOWLEDGE").get(null);

    Object clientBuilder = clientBuilderClass.getConstructor().newInstance();
    clientBuilderClass
        .getMethod("protocols", List.class)
        .invoke(clientBuilder, Collections.singletonList(h2PriorKnowledge));
    Object client = clientBuilderClass.getMethod("build").invoke(clientBuilder);

    Class<?> requestBuilderClass = agentCl.loadClass("datadog.okhttp3.Request$Builder");
    Object requestBuilder = requestBuilderClass.getConstructor().newInstance();
    requestBuilderClass.getMethod("url", String.class).invoke(requestBuilder, url);
    Object request = requestBuilderClass.getMethod("build").invoke(requestBuilder);

    Class<?> requestClass = agentCl.loadClass("datadog.okhttp3.Request");
    Object call = client.getClass().getMethod("newCall", requestClass).invoke(client, request);
    Method executeMethod = call.getClass().getMethod("execute");
    executeMethod.setAccessible(true);
    Object response = executeMethod.invoke(call);
    try {
      int code = (Integer) response.getClass().getMethod("code").invoke(response);
      if (code != 200) {
        throw new AssertionError("Unexpected HTTP status: " + code);
      }
      Object protocol = response.getClass().getMethod("protocol").invoke(response);
      if (!"h2_prior_knowledge".equals(protocol.toString())) {
        throw new AssertionError("Expected HTTP/2 protocol, got: " + protocol);
      }
      Object body = response.getClass().getMethod("body").invoke(response);
      if (body != null) {
        body.getClass().getMethod("string").invoke(body);
      }
    } finally {
      ((Closeable) response).close();
    }

    // Confirm the HTTP/2 reader thread is alive and is a daemon thread.
    String expectedThreadName = "OkHttp " + host;
    Thread readerThread = null;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (readerThread == null && System.nanoTime() < deadline) {
      for (Thread thread : Thread.getAllStackTraces().keySet()) {
        if (expectedThreadName.equals(thread.getName()) && thread.isAlive()) {
          readerThread = thread;
          break;
        }
      }
      if (readerThread == null) {
        Thread.sleep(20);
      }
    }
    if (readerThread == null) {
      throw new AssertionError("HTTP/2 reader thread not found: " + expectedThreadName);
    }
    if (!readerThread.isDaemon()) {
      throw new AssertionError("HTTP/2 reader thread is not a daemon: " + readerThread);
    }
    // Intentionally leave the HTTP/2 connection idle in the pool and return from main().
    // If any OkHttp thread is non-daemon, this JVM will hang instead of exiting promptly.
  }
}
