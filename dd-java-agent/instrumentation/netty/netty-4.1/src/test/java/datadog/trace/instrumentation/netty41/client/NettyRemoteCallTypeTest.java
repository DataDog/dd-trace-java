package datadog.trace.instrumentation.netty41.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

class NettyRemoteCallTypeTest {
  @Test
  void theHostHeaderNamesThePeer() {
    HttpRequest request =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/path?query=1");
    request.headers().set("Host", "service.local:8443");

    assertEquals(
        "remote:http:POST service.local:8443",
        NettyHttpClientDecorator.remoteCallType(request, new EmbeddedChannel()));
  }

  @Test
  void aRequestWithoutAHostHeaderIsNamedAfterTheRemoteAddress() {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    EmbeddedChannel channel = new EmbeddedChannel();

    assertEquals(
        "remote:http:GET " + channel.remoteAddress(),
        NettyHttpClientDecorator.remoteCallType(request, channel));
  }
}
