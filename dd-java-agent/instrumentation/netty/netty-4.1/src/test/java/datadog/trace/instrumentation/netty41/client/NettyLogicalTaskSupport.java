package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/**
 * Fixture of the CPA tests of the Netty HTTP client: a raw-socket HTTP/1.1 server that no
 * instrumentation sees (another service), a Netty client on its own event loop, and a recording
 * sink. Forked tests only: {@link LogicalTasks#CONFIGURED} is read once per JVM.
 */
abstract class NettyLogicalTaskSupport extends AbstractInstrumentationTest {
  static final String LOOP = "test-client-loop-";
  static final String POOL = "test-pool-";
  static final int ROOT = 1;

  // stage functions of the tests: linked before a stage is built on a pending response, since
  // the first lambda linkage can outlast the server's delay and hand the stage a done future
  static final Function<String, String> SAME = response -> response;
  static final BiFunction<String, Throwable, Throwable> FAILURE = (response, failure) -> failure;

  final RecordingSink sink = new RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  Object engine;
  ExecutorService pool;
  EventLoopGroup loop;
  Channel channel;
  ClientHandler handler;
  RawServer server;
  // server behavior of the next requests
  volatile long serverMillis = 100;
  volatile boolean serverClosesAfterHeaders = false;
  // the server answers a request as soon as it read the headers, as one that rejects it early
  volatile boolean serverRespondsBeforeBody = false;

  @BeforeEach
  void start() throws Exception {
    assertTrue(LogicalTasks.CONFIGURED);
    pool = Executors.newFixedThreadPool(2, named(POOL));
    loop = new NioEventLoopGroup(1, named(LOOP));
    server = new RawServer();
    channel = connect();
    handler = channel.pipeline().get(ClientHandler.class);
    // connect and warm up before the engine samples anything: no measured call pays the setup
    get().thenApplyAsync(SAME, pool).get(10, SECONDS);
    CompletableFuture.completedFuture("warm-up").handleAsync(FAILURE, pool).get(10, SECONDS);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
  }

  @AfterEach
  void stop() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    channel.close().sync();
    loop.shutdownGracefully(0, 1, SECONDS).sync();
    server.close();
    pool.shutdownNow();
  }

  Channel connect() throws Exception {
    ClientHandler h = new ClientHandler();
    return new Bootstrap()
        .group(loop)
        .channel(NioSocketChannel.class)
        .handler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast(new HttpClientCodec());
                ch.pipeline().addLast(h);
              }
            })
        .connect(InetAddress.getLoopbackAddress(), server.port)
        .sync()
        .channel();
  }

  String host() {
    return "127.0.0.1:" + server.port;
  }

  String callType() {
    return callType("GET", host());
  }

  static String callType(String method, String peer) {
    return "remote:http:" + method + " " + peer;
  }

  /** The peer a request without a Host header is named after: the channel's remote address. */
  String remoteAddress() {
    InetSocketAddress address = (InetSocketAddress) channel.remoteAddress();
    return address.getHostString() + ":" + address.getPort();
  }

  /** Writes a bodiless GET on {@link #channel} from the calling thread. */
  CompletableFuture<String> get() {
    return get(true);
  }

  /** Writes a bodiless GET carrying the header {@code name: value}, as an AWS SDK call does. */
  CompletableFuture<String> getWithHeader(String name, String value) {
    DefaultFullHttpRequest request =
        new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "/", Unpooled.EMPTY_BUFFER);
    request.headers().set("Host", host());
    request.headers().set(name, value);
    CompletableFuture<String> result = handler.expect();
    channel.writeAndFlush(request);
    return result;
  }

  /** Returns once the event loop finished what it was running when called. */
  void loopBarrier() throws Exception {
    channel.eventLoop().submit(() -> {}).get(10, SECONDS);
  }

  CompletableFuture<String> get(boolean withHostHeader) {
    DefaultFullHttpRequest request =
        new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "/", Unpooled.EMPTY_BUFFER);
    if (withHostHeader) {
      request.headers().set("Host", host());
    }
    CompletableFuture<String> result = handler.expect();
    channel.writeAndFlush(request);
    return result;
  }

  /** Runs {@code body} under a sampled root span, waits for its result and returns the trace id. */
  long underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run().get(10, SECONDS);
    }
    sink.awaitQuiet();
    root.finish();
    return root.getSpanId();
  }

  interface Body {
    CompletableFuture<?> run() throws Exception;
  }

  /** Task ids from which {@code task} was forked, transitively, as the recorded FORK edges say. */
  boolean forkedFromRoot(long trace, int task) {
    int current = task;
    for (int hops = 0; hops < 20 && current != ROOT; hops++) {
      int child = current;
      Integer parent = null;
      for (List<Long> e : sink.edges(trace)) {
        if (e.get(1) == child && e.get(2) == LogicalTaskSink.FORK) {
          parent = e.get(0).intValue();
        }
      }
      if (parent == null) {
        return false;
      }
      current = parent;
    }
    return current == ROOT;
  }

  static ThreadFactory named(String prefix) {
    AtomicInteger count = new AtomicInteger();
    return r -> {
      Thread t = new Thread(r, prefix + count.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
  }

  static List<Long> edge(int from, int to, byte kind) {
    List<Long> edge = new ArrayList<>();
    edge.add((long) from);
    edge.add((long) to);
    edge.add((long) kind);
    return edge;
  }

  static int currentTaskId() {
    LogicalTask task = LogicalTasks.currentTask();
    return task == null ? -1 : task.id();
  }

  /** The user's handler of the client pipeline: completes the future of the request in flight. */
  static final class ClientHandler extends SimpleChannelInboundHandler<HttpObject> {
    private volatile CompletableFuture<String> pending = new CompletableFuture<>();
    // CPA task ids the deliveries ran in, in arrival order
    final List<Integer> responseTasks = new ArrayList<>();
    final List<Integer> lastContentTasks = new ArrayList<>();
    volatile int inactiveTask = -2;
    volatile int userEventTask = -2;

    CompletableFuture<String> expect() {
      CompletableFuture<String> next = new CompletableFuture<>();
      pending = next;
      return next;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, HttpObject msg) {
      if (msg instanceof HttpResponse) {
        synchronized (this) {
          responseTasks.add(currentTaskId());
        }
      }
      if (msg instanceof LastHttpContent) {
        synchronized (this) {
          lastContentTasks.add(currentTaskId());
        }
        pending.complete("ok");
      }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      inactiveTask = currentTaskId();
      pending.completeExceptionally(new IOException("closed by the server"));
      super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
      userEventTask = currentTaskId();
      super.userEventTriggered(ctx, event);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      pending.completeExceptionally(cause);
    }

    synchronized List<Integer> responses() {
      return new ArrayList<>(responseTasks);
    }

    synchronized List<Integer> lastContents() {
      return new ArrayList<>(lastContentTasks);
    }
  }

  /** A minimal keep-alive HTTP/1.1 server on plain sockets, so no instrumentation sees it. */
  final class RawServer {
    final ServerSocket socket;
    final int port;
    private final ExecutorService connections = Executors.newCachedThreadPool(named("test-srv-"));

    RawServer() throws IOException {
      socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      port = socket.getLocalPort();
      connections.execute(() -> {
        try {
          while (true) {
            Socket client = socket.accept();
            connections.execute(() -> serve(client));
          }
        } catch (IOException closed) {
          // the test ended
        }
      });
    }

    private void serve(Socket client) {
      try (Socket c = client) {
        InputStream in = c.getInputStream();
        OutputStream out = c.getOutputStream();
        while (true) {
          String headers = readHeaders(in);
          if (headers == null) {
            return;
          }
          if (serverClosesAfterHeaders) {
            return;
          }
          String lower = headers.toLowerCase();
          if (serverRespondsBeforeBody) {
            // leaves the body unread
          } else if (lower.contains("transfer-encoding: chunked")) {
            readUntilLastChunk(in);
          } else {
            int at = lower.indexOf("content-length:");
            if (at >= 0) {
              int len = Integer.parseInt(lower.substring(at + 15, lower.indexOf('\r', at)).trim());
              for (int i = 0; i < len; i++) {
                in.read();
              }
            }
          }
          Thread.sleep(serverMillis);
          out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(ISO_8859_1));
          out.flush();
        }
      } catch (IOException | InterruptedException e) {
        // the client went away
      }
    }

    private String readHeaders(InputStream in) throws IOException {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      int tail = 0;
      int b;
      while ((b = in.read()) >= 0) {
        bytes.write(b);
        tail = (b == '\r' || b == '\n') ? tail + 1 : 0;
        if (tail == 4) {
          return new String(bytes.toByteArray(), ISO_8859_1);
        }
      }
      return null;
    }

    private void readUntilLastChunk(InputStream in) throws IOException {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      int b;
      while ((b = in.read()) >= 0) {
        bytes.write(b);
        String s = new String(bytes.toByteArray(), ISO_8859_1);
        if (s.endsWith("0\r\n\r\n")) {
          return;
        }
      }
    }

    void close() throws IOException {
      socket.close();
      connections.shutdownNow();
    }
  }

  /** One recorded active segment, with the thread that ran it. */
  static final class Seg {
    final int taskId;
    final String type;
    final String pool;
    final boolean readyKnown;
    final long start;
    final long end;
    final String thread;

    Seg(int taskId, String type, String pool, boolean readyKnown, long start, long end) {
      this.taskId = taskId;
      this.type = type;
      this.pool = pool;
      this.readyKnown = readyKnown;
      this.start = start;
      this.end = end;
      this.thread = Thread.currentThread().getName();
    }

    @Override
    public String toString() {
      return taskId + ":" + type + "@" + thread + "[" + start + "," + end + "]";
    }
  }

  static final class RecordingSink implements LogicalTaskSink {
    private final AtomicLong ticks = new AtomicLong();
    private final Map<Long, List<Seg>> segments = new HashMap<>();
    private final Map<Long, List<List<Long>>> edges = new HashMap<>();
    // trace -> target task -> the tick its FORK edge was written with
    private final Map<Long, Map<Integer, Long>> forkTicks = new HashMap<>();
    private volatile long lastEventNanos = System.nanoTime();

    @Override
    public long currentTicks() {
      return ticks.incrementAndGet();
    }

    @Override
    public boolean supportsEdgeTicks() {
      return true;
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long edgeTicks) {
      if (kind == FORK) {
        forkTicks.computeIfAbsent(localRootSpanId, k -> new HashMap<>()).put(toTaskId, edgeTicks);
      }
      recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
    }

    /** The tick the FORK edge into {@code to} was written with, 0 if it was written without. */
    synchronized long forkTick(long trace, int to) {
      Long tick = forkTicks.getOrDefault(trace, new HashMap<>()).get(to);
      return tick != null ? tick : 0;
    }

    @Override
    public void setCurrentTaskId(int taskId) {}

    @Override
    public synchronized void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      if ((flags & ANCHOR) == 0) {
        segments
            .computeIfAbsent(localRootSpanId, k -> new ArrayList<>())
            .add(
                new Seg(
                    taskId, taskType, poolId, (flags & READY_KNOWN) != 0, startTicks, endTicks));
      }
      lastEventNanos = System.nanoTime();
    }

    @Override
    public synchronized void recordLogicalEdge(
        long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      edges
          .computeIfAbsent(localRootSpanId, k -> new ArrayList<>())
          .add(edge(fromTaskId, toTaskId, kind));
      lastEventNanos = System.nanoTime();
    }

    synchronized List<Seg> segments(long trace) {
      return new ArrayList<>(segments.getOrDefault(trace, new ArrayList<>()));
    }

    synchronized List<Seg> segmentsOf(long trace, int taskId) {
      List<Seg> out = new ArrayList<>();
      for (Seg s : segments(trace)) {
        if (s.taskId == taskId) {
          out.add(s);
        }
      }
      return out;
    }

    synchronized List<Integer> taskIdsOfType(long trace, String type) {
      List<Integer> out = new ArrayList<>();
      for (Seg s : segments(trace)) {
        if (type.equals(s.type) && !out.contains(s.taskId)) {
          out.add(s.taskId);
        }
      }
      return out;
    }

    synchronized List<String> typesSeen() {
      List<String> out = new ArrayList<>();
      for (List<Seg> list : segments.values()) {
        for (Seg s : list) {
          if (!out.contains(s.type)) {
            out.add(s.type);
          }
        }
      }
      return out;
    }

    synchronized List<Long> traces() {
      return new ArrayList<>(segments.keySet());
    }

    synchronized List<List<Long>> edges(long trace) {
      return new ArrayList<>(edges.getOrDefault(trace, new ArrayList<>()));
    }

    synchronized List<List<Long>> allEdges() {
      List<List<Long>> out = new ArrayList<>();
      for (List<List<Long>> list : edges.values()) {
        out.addAll(list);
      }
      return out;
    }

    synchronized String describe(long trace) {
      return "segments " + segments(trace) + " edges " + edges(trace);
    }

    /** Segments are emitted when a scope closes, which can trail the future's completion. */
    void awaitQuiet() throws InterruptedException {
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (System.nanoTime() - lastEventNanos < 200_000_000L && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
    }
  }
}
