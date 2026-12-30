package datadog.trace.instrumentation.netty41;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextKey;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.util.Attribute;
import io.netty.util.DefaultAttributeMap;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class ServerRequestContextTest {
  private static final int PIPELINING_LIMIT = 1000;

  @TableTest({
    "Scenario                       | Earlier request",
    "only the upgrade is pending    | false          ",
    "an earlier response is pending | true           "
  })
  void transfersOnlyTheMatchingRequestAndPreservesItsState(boolean earlierRequest) {
    DefaultAttributeMap connection = new DefaultAttributeMap();
    DefaultAttributeMap stream = new DefaultAttributeMap();
    ContextKey<String> key = ContextKey.named("request");
    ServerRequestContext earlier =
        earlierRequest
            ? ServerRequestContext.add(connection, Context.root().with(key, "earlier"), null)
            : null;
    Context context = Context.root().with(key, "upgrade");
    ServerRequestContext upgrade = ServerRequestContext.add(connection, context, "text/plain");
    upgrade.markResponseStarted();
    upgrade.markResponseAnalyzed();
    upgrade.markBeforeFinishCalled();
    stream.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).set(context);

    assertSame(upgrade, ServerRequestContext.takeRequestHandoff(connection, stream));

    assertSame(earlier, ServerRequestContext.nextResponse(connection));
    assertSame(
        earlier == null ? null : earlier.tracingContext(),
        connection.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).get());
    assertSame(upgrade, ServerRequestContext.nextResponse(stream));
    assertSame(context, stream.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).get());
    assertEquals("text/plain", upgrade.acceptHeader());
    assertTrue(upgrade.isResponseStarted());
    assertTrue(upgrade.isResponseAnalyzed());
    assertTrue(upgrade.isBeforeFinishCalled());
    assertNull(ServerRequestContext.takeRequestHandoff(connection, stream));

    ServerRequestContext.remove(stream, upgrade);

    assertNull(ServerRequestContext.nextResponse(stream));
    assertNull(stream.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).get());
  }

  @Test
  void doesNotTransferAnUnrelatedContext() {
    DefaultAttributeMap connection = new DefaultAttributeMap();
    DefaultAttributeMap stream = new DefaultAttributeMap();
    ServerRequestContext request = ServerRequestContext.add(connection, Context.root(), null);

    Context other = Context.root().with(ContextKey.named("other"), "context");
    stream.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).set(other);

    assertNull(ServerRequestContext.takeRequestHandoff(connection, stream));

    assertSame(request, ServerRequestContext.nextResponse(connection));
    assertNull(ServerRequestContext.currentRequest(stream));
    assertSame(other, stream.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).get());
  }

  @Test
  void doesNotOverwriteAnExistingStreamRequest() {
    DefaultAttributeMap connection = new DefaultAttributeMap();
    DefaultAttributeMap stream = new DefaultAttributeMap();
    ServerRequestContext request = ServerRequestContext.add(connection, Context.root(), null);
    ServerRequestContext existing = ServerRequestContext.add(stream, Context.root(), null);

    assertNull(ServerRequestContext.takeRequestHandoff(connection, stream));

    assertSame(request, ServerRequestContext.nextResponse(connection));
    assertSame(existing, ServerRequestContext.nextResponse(stream));
  }

  @Test
  void clearsRequestContextAndReusesAttributeAcrossRequests() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    ContextKey<String> key = ContextKey.named("request");
    Attribute<Context> attribute = attributes.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY);

    for (String value : new String[] {"first", "second"}) {
      Context context = Context.root().with(key, value);
      ServerRequestContext request = ServerRequestContext.add(attributes, context, null);

      assertSame(context, attribute.get());
      ServerRequestContext.remove(attributes, request);

      assertNull(attribute.get());
      assertSame(attribute, attributes.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY));
      assertNull(ServerRequestContext.nextResponse(attributes));
    }
  }

  @Test
  void disablesTrackingWhenPipeliningLimitIsExceeded() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();

    for (int i = 0; i < PIPELINING_LIMIT; i++) {
      assertNotNull(ServerRequestContext.add(attributes, Context.root(), null));
    }

    assertFalse(ServerRequestContext.canTrackRequest(attributes));
    assertNull(ServerRequestContext.nextResponse(attributes));
    assertNull(attributes.attr(AttributeKeys.CONTEXT_ATTRIBUTE_KEY).get());
    assertNull(ServerRequestContext.add(attributes, Context.root(), null));
  }

  @Test
  void capturesAcceptHeaderValue() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    DefaultHttpHeaders headers = new DefaultHttpHeaders();
    headers.set("accept", "text/html");

    ServerRequestContext serverContext =
        ServerRequestContext.add(attributes, Context.root(), headers.get("accept"));
    headers.set("accept", "application/json");

    assertEquals("text/html", serverContext.acceptHeader());
  }

  @Test
  void reportsOnlyQueuedContextsAsPending() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    ServerRequestContext serverContext = ServerRequestContext.add(attributes, Context.root(), null);

    assertTrue(ServerRequestContext.isPending(attributes, serverContext));

    ServerRequestContext.remove(attributes, serverContext);

    assertFalse(ServerRequestContext.isPending(attributes, serverContext));
  }

  @Test
  void preservesPipelinedContextWhenCompactingQueue() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    ServerRequestContext first = ServerRequestContext.add(attributes, Context.root(), null);
    ServerRequestContext second = ServerRequestContext.add(attributes, Context.root(), null);

    ServerRequestContext.remove(attributes, first);

    assertSame(second, ServerRequestContext.nextResponse(attributes));
    ServerRequestContext.remove(attributes, second);

    ServerRequestContext next = ServerRequestContext.add(attributes, Context.root(), null);
    assertSame(next, ServerRequestContext.nextResponse(attributes));
  }

  @Test
  void preservesFirstContextWhenCompactingAfterRequestFailure() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    ServerRequestContext first = ServerRequestContext.add(attributes, Context.root(), null);
    ServerRequestContext failed = ServerRequestContext.add(attributes, Context.root(), null);

    ServerRequestContext.remove(attributes, failed);

    assertSame(first, ServerRequestContext.nextResponse(attributes));
  }

  @Test
  void tracksBlockedResponseUntilChannelClose() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    ServerRequestContext serverContext = ServerRequestContext.add(attributes, Context.root(), null);

    ServerRequestContext.markResponseBlocked(attributes);
    ServerRequestContext.remove(attributes, serverContext);

    assertTrue(ServerRequestContext.isResponseBlocked(attributes));

    ServerRequestContext.closeAll(attributes);

    assertFalse(ServerRequestContext.isResponseBlocked(attributes));
  }

  @Test
  void tracksBlockedRequestUntilChannelClose() {
    DefaultAttributeMap attributes = new DefaultAttributeMap();

    assertFalse(ServerRequestContext.isRequestBlocked(attributes));

    ServerRequestContext.markRequestBlocked(attributes);

    assertTrue(ServerRequestContext.isRequestBlocked(attributes));

    ServerRequestContext.closeAll(attributes);

    assertFalse(ServerRequestContext.isRequestBlocked(attributes));
  }
}
