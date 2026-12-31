import java.util.List;
import kafka.server.KafkaServer;
import org.apache.kafka.common.network.ListenerName;
import org.apache.kafka.common.protocol.SecurityProtocol;
import org.springframework.kafka.test.core.BrokerAddress;
import org.springframework.kafka.test.rule.KafkaEmbedded;

/**
 * A {@link KafkaEmbedded} whose brokers choose their port when they bind it.
 *
 * <p>spring-kafka-test 1.3's {@code KafkaEmbedded.before()} picks each broker's port by opening and
 * closing a {@code ServerSocket(0)} (KafkaEmbedded.java:187-189), then starts the broker on that
 * port (KafkaEmbedded.java:201). Any socket bound in between, by this JVM or by another process on
 * the machine, can take the port, and the broker fails with "Socket server failed to bind to
 * localhost:N: Address already in use". Here each broker gets port 0, so the kernel picks a free
 * port at bind time, as Kafka's own test utilities do. The broker registers its bound port in
 * ZooKeeper (KafkaServer.scala:272-277 in Kafka 0.11.0.0), and the addresses given to clients are
 * read from it too.
 */
public class EphemeralPortKafkaEmbedded extends KafkaEmbedded {
  private static final ListenerName PLAINTEXT =
      ListenerName.forSecurityProtocol(SecurityProtocol.PLAINTEXT);

  public EphemeralPortKafkaEmbedded(int count, boolean controlledShutdown, String... topics) {
    this(count, controlledShutdown, 2, topics);
  }

  public EphemeralPortKafkaEmbedded(
      int count,
      boolean controlledShutdown,
      int partitions,
      String... topics
  ) {
    super(count, controlledShutdown, partitions, topics);
    setKafkaPorts(new int[count]);
  }

  @Override
  public BrokerAddress getBrokerAddress(int i) {
    return brokerAddress(getKafkaServer(i));
  }

  @Override
  public BrokerAddress[] getBrokerAddresses() {
    List<KafkaServer> servers = getKafkaServers();
    BrokerAddress[] addresses = new BrokerAddress[servers.size()];
    for (int i = 0; i < addresses.length; i++) {
      addresses[i] = brokerAddress(servers.get(i));
    }
    return addresses;
  }

  private static BrokerAddress brokerAddress(KafkaServer server) {
    return new BrokerAddress("127.0.0.1", server.boundPort(PLAINTEXT));
  }
}
