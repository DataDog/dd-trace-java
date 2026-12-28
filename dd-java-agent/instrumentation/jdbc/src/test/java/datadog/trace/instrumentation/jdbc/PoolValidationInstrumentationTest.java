package datadog.trace.instrumentation.jdbc;

import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.mchange.v2.c3p0.ComboPooledDataSource;
import com.mchange.v2.c3p0.ConnectionTester;
import com.mchange.v2.c3p0.impl.DefaultConnectionTester;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.core.DDSpan;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassInjector;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.implementation.bind.annotation.Argument;
import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.tomcat.jdbc.pool.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Public so H2 can call {@link #ping()}.
 *
 * <p>Assertions look for specific spans rather than whole trace shapes: other tests in the same JVM
 * can leave pool classes transformed to emit connection spans.
 */
public class PoolValidationInstrumentationTest extends AbstractInstrumentationTest {
  private static final String URL = "jdbc:h2:mem:pool_validation;DB_CLOSE_DELAY=-1";

  /** Validation query whose calls are counted, so a test can't pass without validating. */
  private static final String VALIDATION_QUERY = "SELECT PING()";

  private static final AtomicInteger PINGS = new AtomicInteger();

  /** Called by H2 for {@code PING()}. */
  public static int ping() {
    PINGS.incrementAndGet();
    return 1;
  }

  @BeforeAll
  static void setUpDatabase() throws Exception {
    Class.forName("org.h2.Driver");
    try (Connection connection = DriverManager.getConnection(URL);
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE ALIAS IF NOT EXISTS PING FOR \""
              + PoolValidationInstrumentationTest.class.getName()
              + ".ping\"");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"hikari", "dbcp2", "tomcat", "c3p0"})
  void validationQueryCreatesNoSpans(String pool) throws Exception {
    try (Pool p = createPool(pool)) {
      DataSource ds = p.dataSource;
      // warm up so the traced borrow reuses an idle connection, which the pool must validate
      ds.getConnection().close();
      // Hikari only re-validates once time has passed since the connection's last use, even with
      // its bypass window at 0
      Thread.sleep(10);

      int pingsBefore = PINGS.get();
      runUnderTrace(
          "parent",
          () -> {
            try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
              statement.execute("SELECT 2 AS app_query");
            }
            return null;
          });
      assertTrue(PINGS.get() > pingsBefore, "the pool didn't validate on borrow");
    }

    // the pool is closed, so no validation from a background thread can arrive late
    assertChildOfParent("SELECT ? AS app_query");
    for (DDSpan span : allSpans()) {
      assertFalse(
          span.getResourceName().toString().contains("PING"), "validation query traced: " + span);
    }
  }

  @Test
  void tomcatInitSqlStaysTraced() throws Exception {
    org.apache.tomcat.jdbc.pool.DataSource ds = tomcatDataSource();
    ds.setInitSQL("SELECT 3 AS init_sql");
    try {
      runUnderTrace(
          "parent",
          () -> {
            ds.getConnection().close();
            return null;
          });
    } finally {
      ds.close();
    }

    assertChildOfParent("SELECT ? AS init_sql");
  }

  @Test
  void tomcatTestOnConnectWithoutInitSqlCreatesNoSpans() throws Exception {
    org.apache.tomcat.jdbc.pool.DataSource ds = tomcatDataSource();
    ds.setValidationQuery(VALIDATION_QUERY);
    ds.setTestOnConnect(true);
    int pingsBefore = PINGS.get();
    try {
      runUnderTrace(
          "parent",
          () -> {
            // the first borrow connects, so Tomcat validates with VALIDATE_INIT
            try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
              statement.execute("SELECT 2 AS app_query");
            }
            return null;
          });
    } finally {
      ds.close();
    }
    assertTrue(PINGS.get() > pingsBefore, "the pool didn't test on connect");

    assertChildOfParent("SELECT ? AS app_query");
    for (DDSpan span : allSpans()) {
      assertFalse(
          span.getResourceName().toString().contains("PING"), "validation query traced: " + span);
    }
  }

  /**
   * An application-supplied validator runs application code, and muting it would also hide the
   * request context SQL RASP needs, so its statements stay traced.
   */
  @ParameterizedTest
  @ValueSource(strings = {"tomcat", "c3p0", "c3p0-default-subclass"})
  void customValidatorsStayTraced(String pool) throws Exception {
    try (Pool p = createPoolWithCustomValidator(pool)) {
      DataSource ds = p.dataSource;
      ds.getConnection().close();
      runUnderTrace(
          "parent",
          () -> {
            ds.getConnection().close();
            return null;
          });
    }

    // traced, not muted; c3p0 may run the check on one of its helper threads, outside the parent
    blockUntilTracesMatch(traces -> find("SELECT ? AS custom_check") != null);
  }

  /** Runs {@code SELECT 4 AS custom_check} on the connection it checks. */
  static boolean customCheck(Connection connection) {
    try (Statement statement = connection.createStatement()) {
      statement.execute("SELECT 4 AS custom_check");
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /** A Tomcat JDBC validator supplied by the application. */
  public static final class CustomTomcatValidator implements Validator {
    @Override
    public boolean validate(Connection connection, int validateAction) {
      return customCheck(connection);
    }
  }

  /** A c3p0 connection tester supplied by the application. */
  public static final class CustomC3p0Tester implements ConnectionTester {
    @Override
    public int activeCheckConnection(Connection connection) {
      return customCheck(connection) ? CONNECTION_IS_OKAY : CONNECTION_IS_INVALID;
    }

    @Override
    public int statusOnException(Connection connection, Throwable throwable) {
      return CONNECTION_IS_INVALID;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CustomC3p0Tester;
    }

    @Override
    public int hashCode() {
      return CustomC3p0Tester.class.hashCode();
    }
  }

  /**
   * The name of an application subclass of c3p0's default tester: c3p0's own {@code
   * connectionTesterIsDefault} flag is still true for it, but it runs application code. c3p0
   * 0.9.5.5 made the default tester final, so the subclass is generated where it can exist, and the
   * case is skipped where it can't.
   */
  private static synchronized String defaultSubclassTesterName() {
    assumeFalse(
        Modifier.isFinal(DefaultConnectionTester.class.getModifiers()),
        "this c3p0's default tester is final, so an application can't subclass it");
    if (defaultSubclassTester == null) {
      defaultSubclassTester =
          new ByteBuddy()
              .subclass(DefaultConnectionTester.class)
              .name(PoolValidationInstrumentationTest.class.getName() + "$DefaultSubclassTester")
              .method(
                  named("activeCheckConnection")
                      .and(takesArguments(Connection.class, String.class, Throwable[].class)))
              .intercept(MethodDelegation.to(CustomCheckDelegate.class))
              .make()
              .load(PoolValidationInstrumentationTest.class.getClassLoader(), sameLoaderStrategy())
              .getLoaded();
    }
    return defaultSubclassTester.getName();
  }

  private static Class<?> defaultSubclassTester;

  /**
   * Defines a generated class in the test's own class loader, where c3p0 can find it by name: with
   * a lookup where one is available (Java 9+), since Java 26 disables the reflective injection by
   * default, and with that injection on Java 8.
   */
  private static ClassLoadingStrategy<ClassLoader> sameLoaderStrategy() {
    return ClassInjector.UsingLookup.isAvailable()
        ? ClassLoadingStrategy.UsingLookup.of(MethodHandles.lookup())
        : ClassLoadingStrategy.Default.INJECTION;
  }

  /** What the generated default-tester subclass runs in place of c3p0's check. */
  public static final class CustomCheckDelegate {
    public static int activeCheckConnection(@Argument(0) Connection connection) {
      return customCheck(connection)
          ? ConnectionTester.CONNECTION_IS_OKAY
          : ConnectionTester.CONNECTION_IS_INVALID;
    }
  }

  private static Pool createPoolWithCustomValidator(String pool) throws Exception {
    switch (pool) {
      case "tomcat":
        org.apache.tomcat.jdbc.pool.DataSource tomcat = tomcatDataSource();
        tomcat.setValidator(new CustomTomcatValidator());
        tomcat.setTestOnBorrow(true);
        tomcat.setValidationInterval(0);
        return new Pool(tomcat, tomcat::close);
      case "c3p0":
      case "c3p0-default-subclass":
        String testerName =
            pool.equals("c3p0") ? CustomC3p0Tester.class.getName() : defaultSubclassTesterName();
        ComboPooledDataSource c3p0 = new ComboPooledDataSource();
        c3p0.setDriverClass("org.h2.Driver");
        c3p0.setJdbcUrl(URL);
        c3p0.setConnectionTesterClassName(testerName);
        c3p0.setTestConnectionOnCheckout(true);
        c3p0.setMinPoolSize(1);
        c3p0.setInitialPoolSize(1);
        c3p0.setMaxPoolSize(1);
        return new Pool(c3p0, c3p0::close);
      default:
        throw new IllegalArgumentException(pool);
    }
  }

  /** Waits for the span with {@code resource} and checks it is a child of the test's parent. */
  private void assertChildOfParent(String resource) {
    blockUntilTracesMatch(traces -> find(resource) != null);
    DDSpan parent = find("parent");
    DDSpan span = find(resource);
    assertEquals("sql", span.getSpanType());
    assertEquals(parent.getSpanId(), span.getParentId(), "not a child of the parent: " + span);
  }

  private DDSpan find(String resource) {
    for (DDSpan span : allSpans()) {
      if (resource.contentEquals(span.getResourceName())) {
        return span;
      }
    }
    return null;
  }

  private List<DDSpan> allSpans() {
    List<DDSpan> spans = new ArrayList<>();
    for (List<DDSpan> trace : writer) {
      spans.addAll(trace);
    }
    return spans;
  }

  private static Pool createPool(String pool) throws Exception {
    switch (pool) {
      case "hikari":
        // Hikari skips the liveness check for a recently used connection; 2.4.0 reads the
        // property without the Ms suffix. The test extension restores system properties.
        System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", "0");
        System.setProperty("com.zaxxer.hikari.aliveBypassWindow", "0");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(URL);
        config.setConnectionTestQuery(VALIDATION_QUERY);
        config.setMaximumPoolSize(1);
        HikariDataSource hikari = new HikariDataSource(config);
        return new Pool(hikari, hikari::close);
      case "dbcp2":
        BasicDataSource dbcp2 = new BasicDataSource();
        dbcp2.setUrl(URL);
        dbcp2.setValidationQuery(VALIDATION_QUERY);
        dbcp2.setTestOnBorrow(true);
        dbcp2.setMaxTotal(1);
        return new Pool(dbcp2, dbcp2::close);
      case "tomcat":
        org.apache.tomcat.jdbc.pool.DataSource tomcat = tomcatDataSource();
        tomcat.setValidationQuery(VALIDATION_QUERY);
        tomcat.setTestOnBorrow(true);
        tomcat.setValidationInterval(0);
        return new Pool(tomcat, tomcat::close);
      case "c3p0":
        ComboPooledDataSource c3p0 = new ComboPooledDataSource();
        c3p0.setDriverClass("org.h2.Driver");
        c3p0.setJdbcUrl(URL);
        c3p0.setPreferredTestQuery(VALIDATION_QUERY);
        c3p0.setTestConnectionOnCheckout(true);
        c3p0.setMinPoolSize(1);
        c3p0.setInitialPoolSize(1);
        c3p0.setMaxPoolSize(1);
        return new Pool(c3p0, c3p0::close);
      default:
        throw new IllegalArgumentException(pool);
    }
  }

  private static org.apache.tomcat.jdbc.pool.DataSource tomcatDataSource() {
    org.apache.tomcat.jdbc.pool.DataSource ds = new org.apache.tomcat.jdbc.pool.DataSource();
    ds.setUrl(URL);
    ds.setDriverClassName("org.h2.Driver");
    ds.setInitialSize(0);
    ds.setMinIdle(0);
    ds.setMaxActive(1);
    return ds;
  }

  private static final class Pool implements AutoCloseable {
    final DataSource dataSource;
    final AutoCloseable closer;

    Pool(DataSource dataSource, AutoCloseable closer) {
      this.dataSource = dataSource;
      this.closer = closer;
    }

    @Override
    public void close() throws Exception {
      closer.close();
    }
  }
}
