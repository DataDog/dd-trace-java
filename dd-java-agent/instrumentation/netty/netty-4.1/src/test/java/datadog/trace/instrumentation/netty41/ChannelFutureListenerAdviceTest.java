package datadog.trace.instrumentation.netty41;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import org.junit.jupiter.api.Test;

class ChannelFutureListenerAdviceTest {

  @Test
  void activateScopeReturnsNullWhenFutureIsNull() {
    assertNull(ChannelFutureListenerInstrumentation.OperationCompleteAdvice.activateScope(null));
  }

  @Test
  void activateScopeReturnsNullWhenChannelIsNull() {
    ChannelFuture future = mock(ChannelFuture.class);
    when(future.cause()).thenReturn(new RuntimeException("connect failed"));
    when(future.channel()).thenReturn(null);

    assertNull(ChannelFutureListenerInstrumentation.OperationCompleteAdvice.activateScope(future));
  }

  @Test
  void activateScopeReturnsNullWhenChannelAttrIsNull() {
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = mock(Channel.class);
    when(future.cause()).thenReturn(new RuntimeException("connect failed"));
    when(future.channel()).thenReturn(channel);
    when(channel.attr(AttributeKeys.CONNECT_PARENT_CONTINUATION_ATTRIBUTE_KEY)).thenReturn(null);

    assertNull(ChannelFutureListenerInstrumentation.OperationCompleteAdvice.activateScope(future));
  }
}
