package datadog.trace.instrumentation.armeria.grpc.server;

import static com.linecorp.armeria.common.RequestContext.mapCurrent;

import com.linecorp.armeria.common.RequestContext;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.net.InetSocketAddress;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the socket peer address from the current Armeria request context.
 *
 * <p>{@code RequestContext.remoteAddress()} cannot be called directly: its return type changed from
 * {@code SocketAddress} to {@code InetSocketAddress} between Armeria 1.22.0 and 1.24.0, so a
 * compiled call only links against one side of that change.
 */
final class ArmeriaPeerAddress {
  private static final Logger log = LoggerFactory.getLogger(ArmeriaPeerAddress.class);

  /** Null when the method cannot be looked up. */
  @Nullable
  private static final MethodHandle REMOTE_ADDRESS =
      new MethodHandles(RequestContext.class.getClassLoader())
          .method(RequestContext.class, "remoteAddress");

  private ArmeriaPeerAddress() {}

  /** Returns the peer address of the current Armeria request, or null if it is not available. */
  @Nullable
  static InetSocketAddress current() {
    if (REMOTE_ADDRESS == null) {
      return null;
    }
    try {
      return mapCurrent(ArmeriaPeerAddress::fromContext, null);
    } catch (Throwable t) {
      log.debug("Could not get the peer address from the Armeria request context", t);
      return null;
    }
  }

  @Nullable
  private static InetSocketAddress fromContext(RequestContext context) {
    try {
      return toInetPeer((Object) REMOTE_ADDRESS.invoke(context));
    } catch (Throwable t) {
      log.debug("Could not read the remote address of the Armeria request", t);
      return null;
    }
  }

  /**
   * Returns the address if it is an IP peer, or null otherwise. Armeria models Unix domain sockets
   * as an {@code InetSocketAddress} whose host is {@code unix:<path>}, so those are skipped too.
   */
  @Nullable
  static InetSocketAddress toInetPeer(@Nullable Object address) {
    if (!(address instanceof InetSocketAddress)) {
      return null;
    }
    InetSocketAddress inetAddress = (InetSocketAddress) address;
    return inetAddress.getHostString().startsWith("unix:") ? null : inetAddress;
  }
}
