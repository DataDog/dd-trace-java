package rabbitmq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import java.io.IOException;
import java.util.function.Supplier;

public abstract class TestChannel implements Channel {
  public Supplier<Connection> connection;
  public Runnable onCall;
  public int calls;

  @Override
  public Connection getConnection() {
    return connection.get();
  }

  @Override
  public AMQP.Queue.DeclareOk queueDeclare() throws IOException {
    called();
    return null;
  }

  @Override
  public GetResponse basicGet(String queue, boolean autoAck) throws IOException {
    called();
    return null;
  }

  @Override
  public void basicPublish(
      String exchange,
      String routingKey,
      boolean mandatory,
      boolean immediate,
      AMQP.BasicProperties properties,
      byte[] body)
      throws IOException {
    called();
  }

  private void called() {
    calls++;
    Runnable callback = onCall;
    if (callback != null) {
      onCall = null;
      callback.run();
    }
  }
}
