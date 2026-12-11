/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package okhttp3.internal.connection;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.internal.http.HttpCodec;
import okhttp3.internal.http.RealInterceptorChain;

/**
 * Replacement {@link ConnectInterceptor} that opens connections capable of negotiating HTTP/2 on a
 * daemon thread when invoked from a non-daemon thread.
 *
 * <p>In OkHttp 3.12.x, {@code Http2Connection.start()} spawns its reader thread with raw {@code new
 * Thread(readerRunnable).start()} instead of {@code Util.threadFactory}, so the reader inherits
 * {@link Thread#isDaemon()} from the thread opening the connection. Running {@link
 * StreamAllocation#newStream} on a daemon thread ensures the HTTP/2 reader is always a daemon
 * thread and does not delay JVM shutdown.
 */
public final class PatchConnectInterceptor implements Interceptor {
  public final OkHttpClient client;

  private static final class DaemonExecutorHolder {
    static final ExecutorService EXECUTOR =
        new ThreadPoolExecutor(
            0,
            Integer.MAX_VALUE,
            1,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            runnable -> {
              Thread thread = new Thread(runnable, "OkHttp Connect");
              thread.setDaemon(true);
              try {
                thread.setContextClassLoader(null);
              } catch (SecurityException ignored) {
                // Proceed with inherited context classloader under restrictive SecurityManager.
              }
              return thread;
            });
  }

  public PatchConnectInterceptor(OkHttpClient client) {
    this.client = client;
  }

  @Override
  public Response intercept(Chain chain) throws IOException {
    RealInterceptorChain realChain = (RealInterceptorChain) chain;
    Request request = realChain.request();
    StreamAllocation streamAllocation = realChain.streamAllocation();

    // We need the network to satisfy this request. Possibly for validating a conditional GET.
    boolean doExtensiveHealthChecks = !request.method().equals("GET");
    HttpCodec httpCodec = newStream(streamAllocation, chain, request, doExtensiveHealthChecks);
    RealConnection connection = streamAllocation.connection();

    return realChain.proceed(request, streamAllocation, httpCodec, connection);
  }

  private HttpCodec newStream(
      StreamAllocation streamAllocation,
      Chain chain,
      Request request,
      boolean doExtensiveHealthChecks)
      throws IOException {
    if (Thread.currentThread().isDaemon() || !mayUseHttp2(client, request)) {
      return streamAllocation.newStream(client, chain, doExtensiveHealthChecks);
    }
    return newStreamOnDaemonThread(streamAllocation, chain, doExtensiveHealthChecks);
  }

  static boolean mayUseHttp2(OkHttpClient client, Request request) {
    Protocol required = request.isHttps() ? Protocol.HTTP_2 : Protocol.H2_PRIOR_KNOWLEDGE;
    return client.protocols().contains(required);
  }

  private HttpCodec newStreamOnDaemonThread(
      StreamAllocation streamAllocation, Chain chain, boolean doExtensiveHealthChecks)
      throws IOException {
    Future<HttpCodec> future =
        DaemonExecutorHolder.EXECUTOR.submit(
            () -> streamAllocation.newStream(client, chain, doExtensiveHealthChecks));
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return future.get();
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof IOException) {
        throw (IOException) cause;
      }
      if (cause instanceof RuntimeException) {
        throw (RuntimeException) cause;
      }
      if (cause instanceof Error) {
        throw (Error) cause;
      }
      throw new IOException(cause);
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
