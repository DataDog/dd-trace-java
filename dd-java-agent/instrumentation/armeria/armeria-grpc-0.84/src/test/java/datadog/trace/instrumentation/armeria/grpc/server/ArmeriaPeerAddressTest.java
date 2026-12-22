package datadog.trace.instrumentation.armeria.grpc.server;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;

class ArmeriaPeerAddressTest {

  @Test
  void returnsInetPeerAsIs() {
    InetSocketAddress peer = new InetSocketAddress(InetAddress.getLoopbackAddress(), 12345);

    assertSame(peer, ArmeriaPeerAddress.toInetPeer(peer));
  }

  /** Same shape as Armeria's {@code DomainSocketAddress}, which 0.84 does not have. */
  @Test
  void skipsUnixDomainSocket() throws UnknownHostException {
    InetAddress unixHost = InetAddress.getByAddress("unix:/tmp/server.sock", new byte[4]);

    assertNull(ArmeriaPeerAddress.toInetPeer(new InetSocketAddress(unixHost, 1)));
  }

  @Test
  void skipsAddressThatIsNotInet() {
    assertNull(ArmeriaPeerAddress.toInetPeer(new SocketAddress() {}));
  }

  @Test
  void skipsMissingAddress() {
    assertNull(ArmeriaPeerAddress.toInetPeer(null));
  }

  @Test
  void returnsNullOutsideArmeriaRequest() {
    assertNull(ArmeriaPeerAddress.current());
  }
}
