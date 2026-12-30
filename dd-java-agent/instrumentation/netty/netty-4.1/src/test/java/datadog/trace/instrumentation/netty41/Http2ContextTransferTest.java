package datadog.trace.instrumentation.netty41;

import static datadog.trace.instrumentation.netty41.AttributeKeys.CLIENT_PARENT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.Http2MultiplexHandlerStreamChannelInstrumentation.PropagateContextAdvice.afterCreate;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextKey;
import io.netty.channel.Channel;
import io.netty.util.Attribute;
import io.netty.util.DefaultAttributeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class Http2ContextTransferTest {
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void consumesRequestAndParentContextsOnceAndReusesTheirAttributes(boolean withParent) {
    Channel parent = channel(null);
    Channel first = channel(parent);
    Channel second = channel(parent);
    Attribute<Context> attribute = parent.attr(CONTEXT_ATTRIBUTE_KEY);
    Context parentContext = Context.root();
    Context context = parentContext.with(ContextKey.named("http2-request"), "request");
    attribute.set(context);
    Attribute<Context> parentAttribute =
        withParent ? parent.attr(CLIENT_PARENT_ATTRIBUTE_KEY) : null;
    if (withParent) {
      parentAttribute.set(parentContext);
    }

    afterCreate(first);
    afterCreate(second);

    assertSame(context, first.attr(CONTEXT_ATTRIBUTE_KEY).get());
    assertNull(attribute.get());
    assertSame(attribute, parent.attr(CONTEXT_ATTRIBUTE_KEY));
    assertFalse(second.hasAttr(CONTEXT_ATTRIBUTE_KEY));
    assertFalse(second.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
    if (withParent) {
      assertSame(parentContext, first.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
      assertNull(parentAttribute.get());
      assertSame(parentAttribute, parent.attr(CLIENT_PARENT_ATTRIBUTE_KEY));
    } else {
      assertFalse(parent.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
      assertFalse(first.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
    }
  }

  @TableTest({
    "Scenario                   | Request attribute | Request context | Stream context",
    "no request attribute       | false             | false           | false         ",
    "request already consumed   | true              | false           | false         ",
    "stream already has context | true              | true            | true          "
  })
  void leavesParentContextAloneWithoutARequestTransfer(
      boolean requestAttribute, boolean requestContext, boolean streamContext) {
    Channel parent = channel(null);
    Channel stream = channel(parent);
    Context context = Context.root();
    parent.attr(CLIENT_PARENT_ATTRIBUTE_KEY).set(context);
    if (requestAttribute) {
      parent.attr(CONTEXT_ATTRIBUTE_KEY).set(requestContext ? context : null);
    }
    if (streamContext) {
      stream.attr(CONTEXT_ATTRIBUTE_KEY).set(context);
    }

    afterCreate(stream);

    assertSame(context, parent.attr(CLIENT_PARENT_ATTRIBUTE_KEY).get());
    assertFalse(stream.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
    if (requestAttribute) {
      assertSame(requestContext ? context : null, parent.attr(CONTEXT_ATTRIBUTE_KEY).get());
    } else {
      assertFalse(parent.hasAttr(CONTEXT_ATTRIBUTE_KEY));
    }
  }

  @Test
  void ignoresChannelsWithoutAParent() {
    Channel channel = channel(null);

    afterCreate(channel);

    assertFalse(channel.hasAttr(CONTEXT_ATTRIBUTE_KEY));
    assertFalse(channel.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
  }

  private static Channel channel(Channel parent) {
    // Avoid pipeline events creating attributes when another test installs Netty instrumentation.
    DefaultAttributeMap attributes = new DefaultAttributeMap();
    Channel channel = mock(Channel.class);
    when(channel.parent()).thenReturn(parent);
    when(channel.hasAttr(CONTEXT_ATTRIBUTE_KEY))
        .thenAnswer(ignored -> attributes.hasAttr(CONTEXT_ATTRIBUTE_KEY));
    when(channel.attr(CONTEXT_ATTRIBUTE_KEY))
        .thenAnswer(ignored -> attributes.attr(CONTEXT_ATTRIBUTE_KEY));
    when(channel.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY))
        .thenAnswer(ignored -> attributes.hasAttr(CLIENT_PARENT_ATTRIBUTE_KEY));
    when(channel.attr(CLIENT_PARENT_ATTRIBUTE_KEY))
        .thenAnswer(ignored -> attributes.attr(CLIENT_PARENT_ATTRIBUTE_KEY));
    return channel;
  }
}
