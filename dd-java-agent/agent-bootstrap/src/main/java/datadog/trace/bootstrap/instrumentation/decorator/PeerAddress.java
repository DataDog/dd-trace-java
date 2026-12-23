package datadog.trace.bootstrap.instrumentation.decorator;

import static datadog.trace.bootstrap.instrumentation.java.net.HostNameResolver.hostName;

import datadog.trace.api.Config;
import datadog.trace.api.KnownTags;
import datadog.trace.bootstrap.instrumentation.api.SpanData;
import datadog.trace.bootstrap.instrumentation.api.TagExtractor;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Extracts the peer tags of a remote {@link InetAddress}: its IP, as {@code peer.ipv4} or {@code
 * peer.ipv6}, and, when the address was resolved and peer hostnames are enabled, {@code
 * peer.hostname}.
 *
 * <p>Resolving the hostname may do a reverse DNS lookup, so don't apply this with {@code
 * span.setTagsFrom(address, extractor)}, which holds the span's tag lock while it runs: call {@code
 * extract} on the span directly.
 */
public final class PeerAddress implements TagExtractor<InetAddress> {
  /**
   * For an address that was resolved from a hostname: sets {@code peer.hostname} when peer
   * hostnames are enabled, which is read once, here, rather than per span.
   */
  public static final PeerAddress RESOLVED = resolved(Config.get());

  /** For an address that wasn't resolved: no {@code peer.hostname}. */
  public static final PeerAddress UNRESOLVED = new PeerAddress(false);

  /** Whether to set {@code peer.hostname}. */
  private final boolean hostname;

  private PeerAddress(boolean hostname) {
    this.hostname = hostname;
  }

  /** The extractor for a resolved address under {@code config}. */
  static PeerAddress resolved(Config config) {
    return new PeerAddress(config.isPeerHostNameEnabled());
  }

  @Override
  public void extract(InetAddress address, SpanData span) {
    String ip = address.getHostAddress();
    if (hostname) {
      span.setTag(KnownTags.PEER_HOSTNAME, hostName(address, ip));
    }
    if (address instanceof Inet4Address) {
      span.setTag(KnownTags.PEER_IPV4, ip);
    } else if (address instanceof Inet6Address) {
      span.setTag(KnownTags.PEER_IPV6, ip);
    }
  }
}
