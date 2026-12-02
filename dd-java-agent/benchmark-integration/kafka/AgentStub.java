import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Minimal stand-in for a Datadog Agent: {@code java AgentStub.java <port>}.
 *
 * <p>Accepts and discards trace payloads with an empty rate-by-service response, and answers 404 to
 * everything else ({@code /info} included), so the tracer falls back to its default endpoint. It
 * keeps the tracer off its failed-send path when no real Agent is running; it doesn't reproduce a
 * real Agent's {@code /info}-driven behavior (client-side stats, dropping unsampled traces).
 */
public class AgentStub {
  public static void main(String[] args) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(Integer.parseInt(args[0])), 64);
    byte[] ok = "{\"rate_by_service\":{}}".getBytes(StandardCharsets.UTF_8);
    server.createContext(
        "/",
        exchange -> {
          try (InputStream in = exchange.getRequestBody()) {
            byte[] buffer = new byte[64 * 1024];
            while (in.read(buffer) >= 0) {
              // discard
            }
          }
          if (exchange.getRequestURI().getPath().endsWith("/traces")) {
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream out = exchange.getResponseBody()) {
              out.write(ok);
            }
          } else {
            exchange.sendResponseHeaders(404, -1);
          }
          exchange.close();
        });
    server.setExecutor(Executors.newFixedThreadPool(2));
    server.start();
  }

  private AgentStub() {}
}
