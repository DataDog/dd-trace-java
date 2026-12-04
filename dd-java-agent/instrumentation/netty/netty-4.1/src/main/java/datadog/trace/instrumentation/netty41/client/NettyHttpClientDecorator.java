package datadog.trace.instrumentation.netty41.client;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_CALL_TASK_ATTRIBUTE_KEY;
import static io.netty.handler.codec.http.HttpHeaderNames.HOST;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.URIUtils;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpClientDecorator;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;

public class NettyHttpClientDecorator extends HttpClientDecorator<HttpRequest, HttpResponse> {

  public static final CharSequence NETTY_CLIENT = UTF8BytesString.create("netty-client");

  public static final NettyHttpClientDecorator DECORATE = new NettyHttpClientDecorator("http://");
  public static final NettyHttpClientDecorator DECORATE_SECURE =
      new NettyHttpClientDecorator("https://");
  public static final CharSequence NETTY_CLIENT_REQUEST =
      UTF8BytesString.create(DECORATE.operationName());

  private final String uriPrefix;

  public NettyHttpClientDecorator(String uriPrefix) {
    this.uriPrefix = uriPrefix;
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"netty", "netty-4.0"};
  }

  @Override
  protected CharSequence component() {
    return NETTY_CLIENT;
  }

  /** CPA only: the Netty HTTP client instrumentation forks the exact call task of each request. */
  @Override
  protected boolean forksExactRemoteCall() {
    return true;
  }

  @Override
  protected String method(final HttpRequest httpRequest) {
    return httpRequest.method().name();
  }

  @Override
  protected URI url(final HttpRequest request) throws URISyntaxException {
    if (request.method().equals(HttpMethod.CONNECT)) {
      return URIUtils.safeParse(uriPrefix + request.uri());
    }
    final URI uri = URIUtils.safeParse(request.uri());
    if (uri == null) {
      return null;
    }
    if ((uri.getHost() == null || uri.getHost().equals("")) && request.headers().contains(HOST)) {
      return URIUtils.safeParse(uriPrefix + request.headers().get(HOST) + request.uri());
    } else {
      return uri;
    }
  }

  @Override
  protected int status(final HttpResponse httpResponse) {
    return httpResponse.status().code();
  }

  @Override
  protected String getRequestHeader(HttpRequest request, String headerName) {
    return request.headers().get(headerName);
  }

  @Override
  protected String getResponseHeader(HttpResponse response, String headerName) {
    return response.headers().get(headerName);
  }

  /**
   * CPA only: forks the remote call task of {@code request} from the issuing task (of {@code
   * context}, which holds the call's span) and keeps it on {@code channel} for the callbacks of its
   * response. A request that is not sampled allocates nothing and clears the task of the request
   * before it, so a reused channel never runs a finished call. The exact call replaces the bounded
   * call of the client span the request is issued under (a WebClient or Play-WS call over Netty).
   */
  public static void forkRemoteCall(Channel channel, Context context, HttpRequest request) {
    LogicalTask call =
        LogicalTasks.hasLiveTraces() && LogicalTasks.traceOf(context) != null
            ? LogicalTasks.forkRemoteCall(context, remoteCallType(request, channel))
            : null;
    if (call != null) {
      LogicalTasks.supersedeBoundedCall(AgentSpan.fromContext(Context.current()));
      channel.attr(CLIENT_CALL_TASK_ATTRIBUTE_KEY).set(call);
    } else {
      clearRemoteCall(channel);
    }
  }

  /**
   * CPA only: drops the call of {@code channel}, so a callback that runs later (an idle event on a
   * pooled keep-alive channel) does not run as a finished call and the channel does not retain its
   * task and trace state.
   */
  public static void clearRemoteCall(Channel channel) {
    if (channel.hasAttr(CLIENT_CALL_TASK_ATTRIBUTE_KEY)) {
      channel.attr(CLIENT_CALL_TASK_ATTRIBUTE_KEY).set(null);
    }
  }

  /** CPA only: the call of the request in flight on {@code channel}, or null when not sampled. */
  public static LogicalTask remoteCall(Channel channel) {
    return LogicalTasks.CONFIGURED && channel.hasAttr(CLIENT_CALL_TASK_ATTRIBUTE_KEY)
        ? channel.attr(CLIENT_CALL_TASK_ATTRIBUTE_KEY).get()
        : null;
  }

  /**
   * CPA only: attaches {@code span} in the task of the call of {@code channel}, for a callback the
   * event loop runs outside the call (no task, or the root's). Null when the channel has no call or
   * the callback already runs in it.
   */
  public static ContextScope attachRemoteCall(Channel channel, AgentSpan span) {
    LogicalTask call = remoteCall(channel);
    if (call == null) {
      return null;
    }
    LogicalTask current = LogicalTasks.currentTask();
    if (current != null && current.id() == call.id()) {
      return null;
    }
    return LogicalTasks.attachRemoteCall(span != null ? span : noopSpan(), call);
  }

  /**
   * CPA only: the calling task sends a body chunk of the request in flight. It joins into the call
   * so the time the call waited for the chunk is not remote time; the head (the fork covers it) and
   * chunks sent after the transport closed the call add none.
   */
  public static void joinSenderIntoCall(Channel channel) {
    LogicalTask call = remoteCall(channel);
    if (call != null) {
      LogicalTasks.onRemoteCallSend(call);
    }
  }

  /** The CPA task type of a call, e.g. {@code remote:http:GET host:8080}: method and peer. */
  public static String remoteCallType(HttpRequest request, Channel channel) {
    String peer = request.headers().get(HOST);
    if (peer == null) {
      SocketAddress address = channel.remoteAddress();
      peer =
          address instanceof InetSocketAddress
              ? ((InetSocketAddress) address).getHostString()
                  + ':'
                  + ((InetSocketAddress) address).getPort()
              : String.valueOf(address);
    }
    return LogicalTasks.REMOTE_CALL_PREFIX + "http:" + request.method().name() + ' ' + peer;
  }
}
