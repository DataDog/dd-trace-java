package datadog.trace.instrumentation.armeria.grpc.server;

import static com.linecorp.armeria.common.RequestContext.mapCurrent;
import static java.util.function.Function.identity;

import com.linecorp.armeria.common.RequestContext;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.net.InetAddress;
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

  /** Port of every Unix domain socket address in Armeria. */
  private static final int DOMAIN_SOCKET_PORT = 1;

  /** Null when the method cannot be looked up. */
  @Nullable
  private static final MethodHandle REMOTE_ADDRESS =
      new MethodHandles(RequestContext.class.getClassLoader())
          .method(RequestContext.class, "remoteAddress");

  private ArmeriaPeerAddress() {}

  /** Returns the remote address of the current Armeria request, or null if it is not available. */
  @Nullable
  static Object current() {
    if (REMOTE_ADDRESS == null) {
      return null;
    }
    try {
      RequestContext context = mapCurrent(identity(), null);
      return context == null ? null : (Object) REMOTE_ADDRESS.invoke(context);
    } catch (Throwable t) { // declared by MethodHandle.invoke
      // The peer address is optional: never let a failed lookup reach the application call
      log.debug("Could not get the peer address from the Armeria request context", t);
      return null;
    }
  }

  /**
   * Returns the address if it is a known IP peer, or null otherwise. Armeria uses an {@code
   * InetSocketAddress} with port 1 for two other cases, which are skipped: {@code 0.0.0.0} for an
   * unknown peer, and the host {@code unix:<path>} for a Unix domain socket.
   */
  @Nullable
  static InetSocketAddress toInetPeer(@Nullable Object address) {
    if (!(address instanceof InetSocketAddress)) {
      return null;
    }
    InetSocketAddress peer = (InetSocketAddress) address;
    InetAddress ip = peer.getAddress();
    if (ip == null || ip.isAnyLocalAddress()) {
      return null;
    }
    // Check the port first: getHostString() formats the IP again for a regular peer
    if (peer.getPort() == DOMAIN_SOCKET_PORT && peer.getHostString().startsWith("unix:")) {
      return null;
    }
    return peer;
  }
}
