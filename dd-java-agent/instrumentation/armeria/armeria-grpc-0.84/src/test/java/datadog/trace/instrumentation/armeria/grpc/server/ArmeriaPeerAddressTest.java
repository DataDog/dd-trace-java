package datadog.trace.instrumentation.armeria.grpc.server;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.nio.file.Paths;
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
    byte[] discardAddress = new byte[16]; // 100::, not a wildcard address
    discardAddress[0] = 1;
    InetAddress unixHost = InetAddress.getByAddress("unix:/tmp/server.sock", discardAddress);

    assertNull(ArmeriaPeerAddress.toInetPeer(new InetSocketAddress(unixHost, 1)));
  }

  /** Uses the real class, to detect a change in how Armeria builds these addresses. */
  @Test
  void skipsArmeriaDomainSocketAddress() throws Exception {
    Class<?> type = null;
    try {
      type = Class.forName("com.linecorp.armeria.common.util.DomainSocketAddress");
    } catch (ClassNotFoundException ignored) {
      // Armeria versions before 1.24 do not have it
    }
    assumeTrue(type != null);

    Object address = type.getMethod("of", Path.class).invoke(null, Paths.get("/tmp/server.sock"));

    assertInstanceOf(InetSocketAddress.class, address);
    assertNull(ArmeriaPeerAddress.toInetPeer(address));
  }

  @Test
  void keepsInetPeerWithPortOne() {
    InetSocketAddress peer = new InetSocketAddress(InetAddress.getLoopbackAddress(), 1);

    assertSame(peer, ArmeriaPeerAddress.toInetPeer(peer));
  }

  /** Armeria reports 0.0.0.0:1 when the channel has no remote address. */
  @Test
  void skipsUnknownPeer() {
    assertNull(ArmeriaPeerAddress.toInetPeer(new InetSocketAddress("0.0.0.0", 1)));
  }

  @Test
  void skipsUnresolvedAddress() {
    assertNull(
        ArmeriaPeerAddress.toInetPeer(InetSocketAddress.createUnresolved("peer.example", 12345)));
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
