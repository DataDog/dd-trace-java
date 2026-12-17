package datadog.footprint;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.h2.jdbcx.JdbcDataSource;

/** Local applications used to capture independently selectable integrations. */
public final class FootprintWorkload {
  public static void main(String[] args) throws Exception {
    Path base = Files.createDirectories(Path.of(args[0]));
    var tomcat = new Tomcat();
    tomcat.setBaseDir(base.toString());
    tomcat.setPort(0);
    var connector = tomcat.getConnector();
    connector.setProperty("address", InetAddress.getByName("127.0.0.1").getHostAddress());
    int capacity = Integer.getInteger("footprint.maxConcurrency", 32);
    connector.setProperty("maxThreads", Integer.toString(capacity));
    connector.setProperty("minSpareThreads", Integer.toString(Math.min(capacity, 32)));
    var context = tomcat.addContext("", base.toString());
    var profile = WorkloadProfile.named(System.getProperty("footprint.profile"));
    var work = new Work(profile, capacity);
    if (profile == WorkloadProfile.SPRING_MESSAGING) {
      Tomcat.addServlet(context, "work", FootprintSpring.dispatcher(work)).setLoadOnStartup(1);
      context.addServletMappingDecoded("/", "work");
    } else {
      Tomcat.addServlet(context, "work", work);
      context.addServletMappingDecoded("/footprint/work", "work");
    }
    tomcat.start();
    int messagesPort =
        profile == WorkloadProfile.SPRING_MESSAGING
            ? FootprintMessaging.startJoint(System.getProperty("footprint.kafka"), capacity)
            : 0;
    FootprintProbe.ready(connector.getLocalPort(), messagesPort);
    tomcat.getServer().await();
  }

  static final class Work extends HttpServlet {
    private final JdbcDataSource datasource;
    private final FootprintMessaging.Operation upload;
    private final Method startSpan;
    private final Method activateSpan;
    private final Method activeSpan;
    private final Method finishSpan;

    Work(WorkloadProfile profile, int capacity) throws Exception {
      datasource = new JdbcDataSource();
      datasource.setURL("jdbc:h2:mem:footprint;DB_CLOSE_DELAY=-1");
      upload = profile == WorkloadProfile.SPRING_MESSAGING ? uploadOnExecutor(capacity) : null;
      if (Boolean.getBoolean("footprint.agent")) {
        String api = "datadog.trace.bootstrap.instrumentation.api.";
        Class<?> tracer = Class.forName(api + "AgentTracer", false, null);
        Class<?> span = Class.forName(api + "AgentSpan", false, null);
        startSpan = tracer.getMethod("startSpan", String.class, CharSequence.class);
        activateSpan = tracer.getMethod("activateSpan", span);
        activeSpan = tracer.getMethod("activeSpan");
        finishSpan = span.getMethod("finish");
      } else {
        startSpan = null;
        activateSpan = null;
        activeSpan = null;
        finishSpan = null;
      }
    }

    private boolean hasActiveSpan() throws ReflectiveOperationException {
      return activeSpan != null && activeSpan.invoke(null) != null;
    }

    private FootprintMessaging.Operation uploadOnExecutor(int capacity) throws IOException {
      Function<Callable<Integer>, Future<Integer>> submit =
          FootprintFixtures.present()
              ? FootprintFixtures.create(
                  "ExecutorFootprint", "submitter", new Class<?>[] {int.class}, capacity)
              : Executors.newFixedThreadPool(capacity)::submit;
      var s3 = FootprintMessaging.aws(false, capacity);
      return held ->
          submit
              .apply(() -> {
                if (held && hasActiveSpan()) FootprintProbe.recordExecutorSpan();
                s3.run(held);
                return 1;
              })
              .get(180, TimeUnit.SECONDS);
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
        throws ServletException, IOException {
      try {
        response.getWriter().print(run(request));
      } catch (Exception error) {
        throw new ServletException(error);
      }
    }

    int run(HttpServletRequest request) throws Exception {
      // Every agent selection sends traffic through the core tracer and writer.
      Object span = startSpan == null ? null : startSpan.invoke(null, "footprint", "work");
      boolean held = "true".equals(request.getParameter("hold"));
      try (AutoCloseable scope =
          span == null ? null : (AutoCloseable) activateSpan.invoke(null, span)) {
        try (Connection connection = datasource.getConnection();
            PreparedStatement statement = connection.prepareStatement("SELECT ?")) {
          statement.setString(1, request.getParameter("value"));
          try (ResultSet result = statement.executeQuery()) {
            result.next();
            int value = result.getInt(1);
            if (upload != null) {
              if (held) FootprintProbe.sample(request, connection, statement, result);
              upload.run(held);
            } else if (held) {
              FootprintProbe.hold(new Object[] {request, connection, statement, result});
            }
            return value;
          }
        }
      } finally {
        if (span != null) finishSpan.invoke(span);
      }
    }
  }
}
