package datadog.trace.instrumentation.grpc.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CPA remote call tasks of gRPC client calls over the Netty transport. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM. The server runs in this JVM untraced, as another
 * service would.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = "integration.grpc-server.enabled", value = "false")
class GrpcLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final String SERVICE = "cpa.Truth";
  static final String UNARY_TYPE = "remote:grpc:UNARY:" + SERVICE + "/Unary";
  static final String STREAM_TYPE = "remote:grpc:SERVER_STREAMING:" + SERVICE + "/Stream";
  static final String BIDI_TYPE = "remote:grpc:BIDI_STREAMING:" + SERVICE + "/Bidi";
  static final String TRANSPORT = "test-transport-";
  static final String CALL_POOL = "test-call-";
  static final int ROOT = 1;

  /** 8-byte big-endian long on the wire, so the test needs no protobuf messages. */
  static final MethodDescriptor.Marshaller<Long> LONG =
      new MethodDescriptor.Marshaller<Long>() {
        @Override
        public InputStream stream(Long value) {
          return new ByteArrayInputStream(ByteBuffer.allocate(8).putLong(value).array());
        }

        @Override
        public Long parse(InputStream in) {
          try {
            byte[] bytes = new byte[8];
            int read = 0;
            while (read < 8) {
              int n = in.read(bytes, read, 8 - read);
              if (n < 0) {
                throw new IOException("short message");
              }
              read += n;
            }
            return ByteBuffer.wrap(bytes).getLong();
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
        }
      };

  static final MethodDescriptor<Long, Long> UNARY =
      MethodDescriptor.<Long, Long>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Unary"))
          .setRequestMarshaller(LONG)
          .setResponseMarshaller(LONG)
          .build();

  static final MethodDescriptor<Long, Long> STREAM =
      MethodDescriptor.<Long, Long>newBuilder()
          .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
          .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Stream"))
          .setRequestMarshaller(LONG)
          .setResponseMarshaller(LONG)
          .build();

  static final MethodDescriptor<Long, Long> BIDI =
      MethodDescriptor.<Long, Long>newBuilder()
          .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
          .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Bidi"))
          .setRequestMarshaller(LONG)
          .setResponseMarshaller(LONG)
          .build();

  private final RecordingSink sink = new RecordingSink();
  // typed Object: test class signatures must not name bootstrap classes
  private Object engine;
  private ExecutorService serverPool;
  private ExecutorService callPool;
  private ExecutorService stagePool;
  private EventLoopGroup serverLoops;
  private EventLoopGroup clientLoops;
  private Server server;
  private ManagedChannel channel;
  // server behavior of the next calls: unary reply delay, delay before the trailers, message count
  private volatile long unaryMillis = 20;
  private volatile long trailersMillis = 0;
  private volatile int messages = 5;
  // the bidi server completes the call on its first message instead of on the halfClose
  private volatile boolean bidiClosesAfterFirstMessage = false;

  @BeforeEach
  void start() throws Exception {
    assertTrue(LogicalTasks.CONFIGURED);
    serverPool = Executors.newFixedThreadPool(4, named("test-server-"));
    callPool = Executors.newFixedThreadPool(2, named(CALL_POOL));
    stagePool = Executors.newFixedThreadPool(1, named("test-stage-"));
    serverLoops = new NioEventLoopGroup(1, named("test-server-loop-"));
    clientLoops = new NioEventLoopGroup(1, named(TRANSPORT));
    server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .bossEventLoopGroup(serverLoops)
            .workerEventLoopGroup(serverLoops)
            .channelType(NioServerSocketChannel.class)
            .executor(serverPool)
            .addService(service())
            .build()
            .start();
    channel =
        NettyChannelBuilder.forAddress("127.0.0.1", server.getPort())
            .usePlaintext()
            .eventLoopGroup(clientLoops)
            .channelType(NioSocketChannel.class)
            .executor(callPool)
            .build();
    // connect before the engine samples anything: no measured call pays the connection setup
    unary(0L).get(10, SECONDS);
    LogicalTasks installed = new LogicalTasks(sink, 1.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(installed);
    engine = installed;
  }

  @AfterEach
  void stop() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    channel.shutdownNow().awaitTermination(5, SECONDS);
    server.shutdownNow().awaitTermination(5, SECONDS);
    clientLoops.shutdownGracefully(0, 1, SECONDS).sync();
    serverLoops.shutdownGracefully(0, 1, SECONDS).sync();
    serverPool.shutdownNow();
    callPool.shutdownNow();
    stagePool.shutdownNow();
  }

  @Test
  void unaryCallGetsOneRemoteTaskForkedFromTheCaller() throws Exception {
    long trace = underRoot(() -> unary(1L));

    List<Integer> calls = sink.taskIdsOfType(trace, UNARY_TYPE);
    assertEquals(1, calls.size(), "one remote call task, segments: " + sink.describe(trace));
    int call = calls.get(0);
    assertTrue(
        sink.edges(trace).contains(edge(ROOT, call, FORK)),
        "forked by the issuing task: " + sink.edges(trace));
    for (Seg s : sink.segmentsOf(trace, call)) {
      if (s.thread.startsWith(TRANSPORT)) {
        assertFalse(s.readyKnown, "a call waits on the remote service, not in a queue: " + s);
      }
    }
  }

  @Test
  void transportCallbacksRunInTheCallTaskNotInTheIssuer() throws Exception {
    long trace = underRoot(() -> unary(1L));

    List<Integer> calls = sink.taskIdsOfType(trace, UNARY_TYPE);
    assertEquals(1, calls.size(), "one remote call task: " + sink.describe(trace));
    int call = calls.get(0);
    assertTrue(
        sink.segmentsOf(trace, call).stream().anyMatch(s -> s.thread.startsWith(TRANSPORT)),
        "the transport callbacks (headers, message) run in the call: " + sink.describe(trace));
    for (Seg s : sink.segmentsOf(trace, ROOT)) {
      assertFalse(s.thread.startsWith(TRANSPORT), "a root segment on a transport thread: " + s);
    }
  }

  @Test
  void eachCallOfATraceGetsItsOwnTask() throws Exception {
    long trace =
        underRoot(() -> {
          CompletableFuture<Long> first = unary(1L);
          CompletableFuture<Long> second = stream(2L);
          return CompletableFuture.allOf(first, second);
        });

    assertEquals(1, sink.taskIdsOfType(trace, UNARY_TYPE).size(), sink.describe(trace));
    assertEquals(1, sink.taskIdsOfType(trace, STREAM_TYPE).size(), sink.describe(trace));
  }

  @Test
  void deliveriesRunInTheCallTaskWithoutTasksPerMessage() throws Exception {
    messages = 5;
    long trace = underRoot(() -> stream(4L));

    int call = sink.taskIdsOfType(trace, STREAM_TYPE).get(0);
    for (String type : sink.typesSeen()) {
      assertFalse(type.startsWith("io.grpc."), "a task per delivery: " + sink.describe(trace));
    }
    List<Seg> deliveries = new ArrayList<>();
    for (Seg s : sink.segmentsOf(trace, call)) {
      if (s.thread.startsWith(CALL_POOL)) {
        deliveries.add(s);
        assertTrue(s.readyKnown, "a delivery is queued on the call executor: " + s);
        assertEquals(CALL_POOL, s.pool);
      }
    }
    assertFalse(deliveries.isEmpty(), "the deliveries ran in the call: " + sink.describe(trace));
    for (Seg s : sink.segments(trace)) {
      assertFalse(
          s.taskId != call && s.thread.startsWith(CALL_POOL),
          "only the call runs on the call executor: " + s);
    }
  }

  @Test
  void aDeliveryInsideTheCallsDrainKeepsTheDrainSegment() throws Exception {
    messages = 5;
    long trace = underRoot(() -> stream(5L));

    Map<String, List<Seg>> byThread = new HashMap<>();
    for (Seg s : sink.segments(trace)) {
      if (s.thread.startsWith(CALL_POOL)) {
        byThread.computeIfAbsent(s.thread, k -> new ArrayList<>()).add(s);
      }
    }
    assertFalse(byThread.isEmpty(), sink.describe(trace));
    for (List<Seg> list : byThread.values()) {
      list.sort((a, b) -> Long.compare(a.start, b.start));
      for (int i = 1; i < list.size(); i++) {
        assertTrue(
            list.get(i).start != list.get(i - 1).end,
            "a drain split at its nested delivery: " + list);
      }
    }
  }

  @Test
  void closeDeliveryCompletesTheConsumerFromTheCallTask() throws Exception {
    // the trailers come after the message's drain ended, so the close schedules a drain of its own
    trailersMillis = 50;
    long trace = underRoot(() -> unary(6L).thenApplyAsync(v -> v + 1, stagePool));

    int call = sink.taskIdsOfType(trace, UNARY_TYPE).get(0);
    List<List<Long>> complete = new ArrayList<>();
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(2) == COMPLETE && e.get(1) != ROOT) {
        complete.add(e); // into the stage; the stage's own edge into the root comes at wake
      }
    }
    assertEquals(1, complete.size(), "edges: " + sink.edges(trace));
    assertEquals(
        call, complete.get(0).get(0).intValue(), "completed by the call: " + sink.describe(trace));
  }

  @Test
  void consumerRequestingTheNextMessageJoinsTheCall() throws Exception {
    messages = 5;
    long trace = underRoot(() -> manualFlowStream(7L));

    int call = sink.taskIdsOfType(trace, STREAM_TYPE).get(0);
    List<List<Long>> requests = new ArrayList<>();
    int rootJoins = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(2) == JOIN_AND && e.get(1) == call) {
        if (e.get(0) == ROOT) {
          rootJoins++;
        } else {
          requests.add(e);
        }
      }
    }
    // the root's halfClose edge is the sender's; its start-time request() adds none
    assertEquals(1, rootJoins, "only the halfClose edge from the root: " + sink.edges(trace));
    assertTrue(
        requests.size() >= messages - 1, "a request per consumed message: " + sink.edges(trace));
    for (List<Long> e : requests) {
      assertTrue(
          e.get(0) != call && e.get(0) != 0,
          "from the consumer task that asked: " + sink.describe(trace));
    }
  }

  @Test
  void requestsMadeWhileDemandIsOutstandingAddNoJoinIntoTheCall() throws Exception {
    messages = 5;
    // the first message asks for ten, so the single requests after it find demand outstanding
    long trace = underRoot(() -> manualFlowStream(10L, 10));

    int call = sink.taskIdsOfType(trace, STREAM_TYPE).get(0);
    List<List<Long>> requests = new ArrayList<>();
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(2) == JOIN_AND && e.get(1) == call && e.get(0) != ROOT && e.get(0) != call) {
        requests.add(e);
      }
    }
    assertEquals(
        1,
        requests.size(),
        "only the request that found the call without demand: " + sink.describe(trace));
  }

  @Test
  void automaticFlowControlAddsNoJoinIntoTheCall() throws Exception {
    messages = 5;
    long trace = underRoot(() -> stream(8L));

    int call = sink.taskIdsOfType(trace, STREAM_TYPE).get(0);
    int rootJoins = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.equals(edge(ROOT, call, JOIN_AND))) {
        rootJoins++; // the sender's halfClose edge, not a request
      } else {
        assertFalse(
            e.get(1) == call && e.get(2) != FORK, "an input into the call: " + sink.edges(trace));
      }
    }
    assertEquals(1, rootJoins, "only the halfClose edge from the root: " + sink.edges(trace));
  }

  @Test
  void halfCloseJoinsTheSenderIntoTheCallOnce() throws Exception {
    long trace = underRoot(() -> unary(9L));

    int call = sink.taskIdsOfType(trace, UNARY_TYPE).get(0);
    int sends = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(1) == call && e.get(2) == JOIN_AND) {
        assertEquals(edge(ROOT, call, JOIN_AND), e, "from the sending task: " + sink.edges(trace));
        sends++;
      }
    }
    // the one request message of a unary call adds none: the halfClose edge covers it
    assertEquals(1, sends, "one send edge into the call: " + sink.edges(trace));
  }

  @Test
  void eachMessageOfAStreamingCallJoinsItsSenderIntoTheCall() throws Exception {
    int sent = 4;
    long trace = underRoot(() -> bidiStream(sent));

    int call = sink.taskIdsOfType(trace, BIDI_TYPE).get(0);
    int sender = 0;
    int sends = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(1) == call && e.get(2) == JOIN_AND) {
        assertTrue(
            e.get(0) != ROOT && e.get(0) != call && e.get(0) != 0,
            "from the task that sends, not the issuer: " + sink.edges(trace));
        assertTrue(sender == 0 || sender == e.get(0), "one sender: " + sink.edges(trace));
        sender = e.get(0).intValue();
        sends++;
      }
    }
    assertEquals(
        sent + 1, sends, "a send edge per message and one for halfClose: " + sink.edges(trace));
  }

  @Test
  void sendingIntoAClosedCallAddsNoEdge() throws Exception {
    bidiClosesAfterFirstMessage = true;
    long trace = underRoot(this::bidiSendingAfterTheClose);

    int call = sink.taskIdsOfType(trace, BIDI_TYPE).get(0);
    int sends = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(1) == call && e.get(2) == JOIN_AND) {
        sends++;
      }
    }
    // the message sent into the open call; the next message and the halfClose follow the close
    assertEquals(1, sends, "one send edge, none after the close: " + sink.edges(trace));
  }

  @Test
  void callsGetTheExactTaskAndNoBoundedOne() throws Exception {
    long trace = underRoot(() -> unary(1L));

    for (String type : sink.typesSeen()) {
      assertFalse(type.contains(":bounded:"), "the generic client hook forked a call: " + type);
    }
    assertEquals(1, sink.taskIdsOfType(trace, UNARY_TYPE).size(), sink.describe(trace));
    int remote = 0;
    for (String type : sink.typesSeen()) {
      remote += type.startsWith(LogicalTasks.REMOTE_CALL_PREFIX) ? 1 : 0;
    }
    assertEquals(1, remote, "one remote call type, not two: " + sink.typesSeen());
  }

  @Test
  void callOfAnUnsampledTraceGetsNoTask() throws Exception {
    LogicalTasks.uninstall((LogicalTasks) engine);
    LogicalTasks unsampled = new LogicalTasks(sink, 0.0, 5000, SECONDS.toNanos(60));
    LogicalTasks.install(unsampled);
    engine = unsampled;

    underRoot(() -> unary(3L));

    assertTrue(sink.typesSeen().isEmpty(), "segments: " + sink.typesSeen());
    assertTrue(sink.allEdges().isEmpty(), "edges: " + sink.allEdges());
  }

  // ---- helpers

  /** Runs {@code body} under a sampled root span, waits for its result and returns the trace id. */
  long underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    CompletableFuture<?> result;
    try (ContextScope ignored = activateSpan(root)) {
      result = body.run();
      result.get(10, SECONDS);
    }
    sink.awaitQuiet();
    root.finish();
    return root.getSpanId();
  }

  interface Body {
    CompletableFuture<?> run() throws Exception;
  }

  CompletableFuture<Long> unary(long request) {
    CompletableFuture<Long> result = new CompletableFuture<>();
    ClientCalls.asyncUnaryCall(
        channel.newCall(UNARY, CallOptions.DEFAULT), request, completingObserver(result));
    return result;
  }

  CompletableFuture<Long> stream(long request) {
    CompletableFuture<Long> result = new CompletableFuture<>();
    ClientCalls.asyncServerStreamingCall(
        channel.newCall(STREAM, CallOptions.DEFAULT), request, completingObserver(result));
    return result;
  }

  /**
   * A streaming call with manual flow control: each message is handed to a consumer on the stage
   * pool, which asks for the next one when it is done with it.
   */
  CompletableFuture<Long> manualFlowStream(long request) {
    return manualFlowStream(request, 1);
  }

  /**
   * {@link #manualFlowStream(long)} whose consumer asks for {@code firstAsk} messages after the
   * first one, then for one at a time.
   */
  CompletableFuture<Long> manualFlowStream(long request, int firstAsk) {
    CompletableFuture<Long> result = new CompletableFuture<>();
    ClientCalls.asyncServerStreamingCall(
        channel.newCall(STREAM, CallOptions.DEFAULT),
        request,
        new ClientResponseObserver<Long, Long>() {
          private volatile ClientCallStreamObserver<Long> requests;
          private final AtomicLong consumed = new AtomicLong();

          @Override
          public void beforeStart(ClientCallStreamObserver<Long> stream) {
            requests = stream;
            stream.disableAutoRequestWithInitial(1);
          }

          @Override
          public void onNext(Long value) {
            boolean first = consumed.getAndIncrement() == 0;
            stagePool.execute(() -> {
              sleep(3);
              requests.request(first ? firstAsk : 1);
            });
          }

          @Override
          public void onError(Throwable error) {
            result.completeExceptionally(error);
          }

          @Override
          public void onCompleted() {
            result.complete(0L);
          }
        });
    return result;
  }

  /**
   * A bidi call whose messages and halfClose are sent by a task of the stage pool, not the issuer.
   */
  CompletableFuture<Long> bidiStream(int count) {
    CompletableFuture<Long> result = new CompletableFuture<>();
    StreamObserver<Long> requests =
        ClientCalls.asyncBidiStreamingCall(
            channel.newCall(BIDI, CallOptions.DEFAULT), completingObserver(result));
    stagePool.execute(() -> {
      for (long i = 0; i < count; i++) {
        sleep(3);
        requests.onNext(i);
      }
      requests.onCompleted();
    });
    return result;
  }

  /**
   * A bidi call that the server closes on the first message; the stage pool's task sends one more
   * message and the halfClose only once the call's observer has been completed.
   */
  CompletableFuture<Long> bidiSendingAfterTheClose() {
    CompletableFuture<Long> closed = new CompletableFuture<>();
    CompletableFuture<Long> result = new CompletableFuture<>();
    StreamObserver<Long> requests =
        ClientCalls.asyncBidiStreamingCall(
            channel.newCall(BIDI, CallOptions.DEFAULT), completingObserver(closed));
    stagePool.execute(() -> {
      try {
        requests.onNext(0L);
        closed.get(10, SECONDS);
        requests.onNext(1L);
        requests.onCompleted();
        result.complete(1L);
      } catch (Exception e) {
        result.completeExceptionally(e);
      }
    });
    return result;
  }

  /** A unary observer that completes its future in onCompleted, like a client wrapper. */
  static StreamObserver<Long> completingObserver(CompletableFuture<Long> result) {
    return new StreamObserver<Long>() {
      private final AtomicLong last = new AtomicLong();

      @Override
      public void onNext(Long value) {
        last.set(value);
      }

      @Override
      public void onError(Throwable error) {
        result.completeExceptionally(error);
      }

      @Override
      public void onCompleted() {
        result.complete(last.get());
      }
    };
  }

  private ServerServiceDefinition service() {
    return ServerServiceDefinition.builder(SERVICE)
        .addMethod(
            UNARY,
            ServerCalls.asyncUnaryCall((Long request, StreamObserver<Long> out) -> {
              sleep(unaryMillis);
              out.onNext(request);
              sleep(trailersMillis);
              out.onCompleted();
            }))
        .addMethod(
            STREAM,
            ServerCalls.asyncServerStreamingCall((Long request, StreamObserver<Long> out) -> {
              for (int i = 0; i < messages; i++) {
                sleep(2);
                out.onNext((long) i);
              }
              sleep(trailersMillis);
              out.onCompleted();
            }))
        .addMethod(
            BIDI,
            ServerCalls.asyncBidiStreamingCall((StreamObserver<Long> out) ->
                new StreamObserver<Long>() {
                  private boolean closed;

                  @Override
                  public void onNext(Long value) {
                    out.onNext(value);
                    if (bidiClosesAfterFirstMessage && !closed) {
                      closed = true;
                      out.onCompleted();
                    }
                  }

                  @Override
                  public void onError(Throwable error) {}

                  @Override
                  public void onCompleted() {
                    if (!closed) {
                      closed = true;
                      out.onCompleted();
                    }
                  }
                }))
        .build();
  }

  static void sleep(long millis) {
    if (millis <= 0) {
      return;
    }
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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

  /** One recorded active segment, with the thread that ran it. */
  static final class Seg {
    final int taskId;
    final String type;
    final String pool;
    final boolean readyKnown;
    final long ready;
    final long start;
    final long end;
    final String thread;

    Seg(
        int taskId,
        String type,
        String pool,
        boolean readyKnown,
        long ready,
        long start,
        long end) {
      this.taskId = taskId;
      this.type = type;
      this.pool = pool;
      this.readyKnown = readyKnown;
      this.ready = ready;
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
    // per trace: from, to, kind
    private final Map<Long, List<List<Long>>> edges = new HashMap<>();
    private volatile long lastEventNanos = System.nanoTime();

    @Override
    public long currentTicks() {
      return ticks.incrementAndGet();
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
                    taskId,
                    taskType,
                    poolId,
                    (flags & READY_KNOWN) != 0,
                    readyTicks,
                    startTicks,
                    endTicks));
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
