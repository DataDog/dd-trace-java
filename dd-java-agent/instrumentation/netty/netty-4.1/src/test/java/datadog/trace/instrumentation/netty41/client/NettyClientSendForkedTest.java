package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.JOIN_AND;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Request body chunks the Netty client sends join their sending task into the call. */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
class NettyClientSendForkedTest extends NettyLogicalTaskSupport {

  /** Writes the head of a chunked request from the calling thread. */
  CompletableFuture<String> chunkedHead() {
    DefaultHttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
    request.headers().set("Host", host());
    request.headers().set("Transfer-Encoding", "chunked");
    CompletableFuture<String> result = handler.expect();
    channel.writeAndFlush(request);
    return result;
  }

  /** Writes {@code content} from a pool task, as another task of the trace would. */
  void writeFromAnotherTask(Object content) throws Exception {
    pool.submit(
            () -> {
              ChannelFuture written = channel.writeAndFlush(content);
              written.awaitUninterruptibly(5, SECONDS);
            })
        .get(10, SECONDS);
  }

  int joinsInto(long trace, int call) {
    int joins = 0;
    for (List<Long> e : sink.edges(trace)) {
      if (e.get(1) == call && e.get(2) == JOIN_AND) {
        assertTrue(e.get(0) != call, "a join of the call into itself: " + e);
        joins++;
      }
    }
    return joins;
  }

  @Test
  void eachBodyChunkJoinsItsSenderIntoTheCall() throws Exception {
    long trace =
        underRoot(() -> {
          CompletableFuture<String> response = chunkedHead();
          for (int i = 0; i < 3; i++) {
            writeFromAnotherTask(new DefaultHttpContent(Unpooled.copiedBuffer("abc", US_ASCII)));
          }
          writeFromAnotherTask(LastHttpContent.EMPTY_LAST_CONTENT);
          return response;
        });

    int call = sink.taskIdsOfType(trace, callType("POST", host())).get(0);
    // the head adds none: the fork covers it; three chunks and the last content add one each
    assertEquals(4, joinsInto(trace, call), "send edges: " + sink.edges(trace));
  }

  @Test
  void aChunkSentAfterTheCallEndedJoinsNothing() throws Exception {
    serverRespondsBeforeBody = true;
    long trace =
        underRoot(() -> {
          CompletableFuture<String> response = chunkedHead();
          response.get(10, SECONDS);
          writeFromAnotherTask(new DefaultHttpContent(Unpooled.copiedBuffer("late", US_ASCII)));
          return response;
        });

    List<Integer> calls = sink.taskIdsOfType(trace, callType("POST", host()));
    assertEquals(1, calls.size(), "one call task: " + sink.describe(trace));
    assertEquals(0, joinsInto(trace, calls.get(0)), "send edges: " + sink.edges(trace));
  }
}
