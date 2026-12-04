package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.FORK;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Characterization of the traced Netty HTTP server: its event loop work belongs to the server's
 * local root, an executor hand-off is a fork from that root, and the response written back from the
 * executor thread is a task forked from the executor task.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyServerEventLoopForkedTest extends NettyLogicalTaskSupport {
  static final String SERVER_LOOP = "test-server-loop-";

  @Test
  void handOffToAnExecutorAndTheWriteBackAreForkedTasksOfTheServerRoot() throws Exception {
    EventLoopGroup serverLoop = new NioEventLoopGroup(1, named(SERVER_LOOP));
    try {
      io.netty.channel.Channel serverChannel =
          new ServerBootstrap()
              .group(serverLoop)
              .channel(NioServerSocketChannel.class)
              .childHandler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                      ch.pipeline().addLast(new HttpServerCodec());
                      ch.pipeline().addLast(new HandOff());
                    }
                  })
              .bind(InetAddress.getLoopbackAddress(), 0)
              .sync()
              .channel();
      int port = ((java.net.InetSocketAddress) serverChannel.localAddress()).getPort();
      sink.awaitQuiet();
      try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
        socket
            .getOutputStream()
            .write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(US_ASCII));
        InputStream in = socket.getInputStream();
        while (in.read() >= 0) {
          // until the server closes
        }
      }
      sink.awaitQuiet();

      List<Long> traces = sink.traces();
      assertEquals(1, traces.size(), "one trace, the server's: " + traces);
      long trace = traces.get(0);
      assertTrue(
          sink.segmentsOf(trace, ROOT).stream().anyMatch(s -> s.thread.startsWith(SERVER_LOOP)),
          "the decode and handler run in the server root: " + sink.describe(trace));
      Integer executorTask = null;
      for (Seg s : sink.segments(trace)) {
        if (s.thread.startsWith(POOL)) {
          executorTask = s.taskId;
        }
      }
      assertNotNull(executorTask, "the executor ran a task: " + sink.describe(trace));
      assertTrue(
          sink.edges(trace).contains(edge(ROOT, executorTask, FORK)),
          "forked from the server root: " + sink.edges(trace));
      Integer writeTask = null;
      for (Seg s : sink.segments(trace)) {
        if (s.thread.startsWith(SERVER_LOOP) && s.taskId != ROOT) {
          writeTask = s.taskId;
        }
      }
      assertNotNull(writeTask, "the write back is a task: " + sink.describe(trace));
      assertTrue(
          sink.edges(trace).contains(edge(executorTask, writeTask, FORK)),
          "forked from the executor task: " + sink.edges(trace));
    } finally {
      serverLoop.shutdownGracefully(0, 1, SECONDS).sync();
    }
  }

  /** Answers each request from the executor pool after a short delay. */
  final class HandOff extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
      if (msg instanceof HttpRequest) {
        pool.execute(() -> {
          try {
            Thread.sleep(20);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          ctx.writeAndFlush(
                  new DefaultFullHttpResponse(
                      HttpVersion.HTTP_1_1,
                      HttpResponseStatus.OK,
                      Unpooled.copiedBuffer("ok", US_ASCII)))
              .addListener(f -> ctx.close());
        });
      }
    }
  }
}
