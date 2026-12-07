package datadog.footprint;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.Uuid;

/** Single-node KRaft broker outside the measured process. */
final class FootprintKafkaBroker implements AutoCloseable {
  final String address;
  private final Process process;
  private final Thread cleanup;

  FootprintKafkaBroker(String javaHome, Path classpath, Path directory) throws Exception {
    int brokerPort;
    int controllerPort;
    try (var brokerSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        var controllerSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      brokerPort = brokerSocket.getLocalPort();
      controllerPort = controllerSocket.getLocalPort();
    }
    address = "127.0.0.1:" + brokerPort;
    Path config = directory.resolve("server.properties");
    var settings = new java.util.Properties();
    settings.putAll(
        Map.of(
            "process.roles", "broker,controller",
            "node.id", "1",
            "listeners", "PLAINTEXT://" + address + ",CONTROLLER://127.0.0.1:" + controllerPort,
            "advertised.listeners", "PLAINTEXT://" + address,
            "controller.listener.names", "CONTROLLER",
            "controller.quorum.voters", "1@127.0.0.1:" + controllerPort,
            "log.dirs", directory.resolve("data").toString(),
            "offsets.topic.replication.factor", "1",
            "transaction.state.log.replication.factor", "1",
            "transaction.state.log.min.isr", "1"));
    try (var stream = Files.newOutputStream(config)) {
      settings.store(stream, "Local footprint broker");
    }
    String java = Path.of(javaHome, "bin", "java").toString();
    Footprint.command(
        List.of(
            java,
            "-cp",
            classpath.toString(),
            "kafka.tools.StorageTool",
            "format",
            "-t",
            Uuid.randomUuid().toString(),
            "-c",
            config.toString()));
    Path log = directory.resolve("broker.log");
    process =
        new ProcessBuilder(
                java,
                "-Xmx384m",
                "-XX:ActiveProcessorCount=2",
                "-cp",
                classpath.toString(),
                "kafka.Kafka",
                config.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    cleanup = new Thread(process::destroy, "footprint-kafka-cleanup");
    Runtime.getRuntime().addShutdownHook(cleanup);
    try (var admin =
        Admin.create(Map.of("bootstrap.servers", address, "request.timeout.ms", "5000"))) {
      admin
          .createTopics(List.of(new NewTopic("footprint", 1, (short) 1)))
          .all()
          .get(35, TimeUnit.SECONDS);
    } catch (Exception failure) {
      close();
      throw new IllegalStateException("Local Kafka broker failed. See " + log, failure);
    }
  }

  @Override
  public void close() throws InterruptedException {
    process.destroy();
    if (!process.waitFor(10, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      process.waitFor(10, TimeUnit.SECONDS);
    }
    Runtime.getRuntime().removeShutdownHook(cleanup);
  }
}
