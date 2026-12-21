package datadog.trace.agent.test.server.http;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// Adapted from
// https://github.com/stefano-lupo/Java-Proxy-Server/blob/master/src/RequestHandler.java
public final class HttpProxy implements Closeable {
  private final ExecutorService executorService;
  private final ServerSocket serverSocket;
  private final URI target;
  private final Collection<Socket> openSockets = new CopyOnWriteArrayList<>();
  public final int port;
  private final AtomicInteger requestCount = new AtomicInteger();

  @SuppressForbidden
  HttpProxy(URI target) throws IOException {
    this.target = target;
    InetAddress proxyAddress = InetAddress.getByName("localhost");
    if (!proxyAddress.isLoopbackAddress()) {
      throw new IOException("localhost must resolve to a loopback address");
    }
    serverSocket = new ServerSocket(0, 0, proxyAddress);
    serverSocket.setSoTimeout(0);
    port = serverSocket.getLocalPort();
    executorService =
        Executors.newCachedThreadPool(r -> {
          final Thread thread = new Thread(null, r, "Http Proxy: " + port);
          thread.setDaemon(true);
          return thread;
        });
    executorService.execute(new SocketAcceptor());
    System.out.println("Started proxy server " + this + " on port " + port);
  }

  @Override
  public void close() throws IOException {
    executorService.shutdown();
    serverSocket.close();
    for (Socket socket : openSockets) {
      socket.close();
    }
    try {
      executorService.awaitTermination(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
    }
  }

  public int requestCount() {
    return requestCount.get();
  }

  private final class SocketAcceptor implements Runnable {
    @Override
    public void run() {
      while (!Thread.currentThread().isInterrupted() && !serverSocket.isClosed()) {
        try {
          // Only accepts one request at a time (not multi-threaded).
          Socket clientToProxy = serverSocket.accept();
          requestCount.incrementAndGet();
          clientToProxy.setSoTimeout(0);
          openSockets.add(clientToProxy);
          executorService.execute(new Handler(clientToProxy));
        } catch (Exception e) {
          if (!executorService.isShutdown()) {
            e.printStackTrace();
          }
        }
      }
    }
  }

  @SuppressForbidden
  public final class Handler implements Runnable {
    private final Socket clientToProxy;

    public Handler(Socket clientToProxy) {
      this.clientToProxy = clientToProxy;
    }

    @Override
    @SuppressForbidden
    public void run() {
      try {
        BufferedReader clientToProxyIn =
            new BufferedReader(
                new InputStreamReader(clientToProxy.getInputStream(), StandardCharsets.ISO_8859_1));
        OutputStreamWriter clientToProxyOut =
            new OutputStreamWriter(clientToProxy.getOutputStream(), StandardCharsets.ISO_8859_1);

        String requestString = clientToProxyIn.readLine();
        System.out.println("Request Received " + requestString);
        String header;
        while ((header = clientToProxyIn.readLine()) != null && !header.isEmpty()) {
          System.out.println("Remainder(" + header.length() + "):" + header);
        }

        if (header == null
            || requestString == null
            || !requestString.startsWith("CONNECT " + target.getRawAuthority() + " ")) {
          try {
            clientToProxyOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n");
            clientToProxyOut.flush();
          } finally {
            openSockets.remove(clientToProxy);
            clientToProxy.close();
          }
          return;
        }

        Socket proxyToServer = new Socket(target.getHost(), target.getPort());
        openSockets.add(proxyToServer);
        proxyToServer.setSoTimeout(0);

        clientToProxyOut.write("HTTP/1.0 200 Connection established\r\n\r\n");
        clientToProxyOut.flush();

        executorService.execute(new AsyncPipe(clientToProxy, proxyToServer));
        executorService.execute(new AsyncPipe(proxyToServer, clientToProxy));
        System.out.println("Connection pipes established");
      } catch (Exception e) {
        if (!executorService.isShutdown()) {
          e.printStackTrace();
        }
      }
    }
  }

  private class AsyncPipe implements Runnable {
    private final Socket input;
    private final Socket output;

    @SuppressForbidden
    private AsyncPipe(Socket input, Socket output) {
      this.input = input;
      this.output = output;
      System.out.println("Starting: " + this);
    }

    @Override
    @SuppressForbidden
    public void run() {
      try {
        // Read byte by byte from client and send directly to server
        byte[] buffer = new byte[4096];
        int read;
        InputStream inputStream = input.getInputStream();
        OutputStream outputStream = output.getOutputStream();
        do {
          read = inputStream.read(buffer);
          System.out.println(this + " -> " + read);
          if (read > 0) {
            outputStream.write(buffer, 0, read);
            if (inputStream.available() < 1) {
              outputStream.flush();
            }
          }
        } while (read >= 0 && !executorService.isShutdown());
        System.out.println("Done: " + this);
      } catch (SocketException e) {
        // ignore sockets getting closed.
      } catch (IOException e) {
        if (!executorService.isShutdown()) {
          e.printStackTrace();
        }
      } finally {
        openSockets.remove(input);
        try {
          output.close();
        } catch (IOException e) {
          e.printStackTrace();
        }
      }
    }
  }
}
