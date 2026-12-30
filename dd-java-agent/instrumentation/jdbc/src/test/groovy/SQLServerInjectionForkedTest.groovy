import com.microsoft.sqlserver.jdbc.SQLServerConnection
import com.microsoft.sqlserver.jdbc.SQLServerPreparedStatement
import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.api.DDSpanTypes
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.api.config.TraceInstrumentationConfig
import test.TestConnection
import test.TestDatabaseMetaData
import test.TestStatement

import java.sql.Connection

abstract class InjectionForkedTest extends InstrumentationSpecification {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()

    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "full")
    injectSysConfig("service.name", "my_service_name")
  }

  static query = "SELECT 1"
  static serviceInjection = "ddps='my_service_name',dddbs='sqlserver',ddh='localhost',dddb='testdb'"
}

class SQLServerInjectionForkedTest extends InjectionForkedTest {
  def "SQL Server appends comment for JDBC escape call #sql"() {
    setup:
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.execute(sql)

    then:
    assert statement.sql == "${sql} /*${serviceInjection}*/"

    where:
    sql << [
      "{call dbo.get_user_widgets(1)}",
      "{ call dbo.get_user_widgets(1) }",
      "{? = call dbo.get_user_widgets(1)}",
      " \t{call dbo.get_user_widgets(1)}"
    ]
  }

  def "SQL Server no trace injection with full propagation mode"() {
    setup:
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeQuery(query)

    then:
    // Should only have service metadata, not traceparent, because SQL Server uses CONTEXT_INFO
    assert statement.sql == "/*${serviceInjection}*/ ${query}"
    // Verify that the SQL does NOT contain traceparent
    assert !statement.sql.contains("traceparent")
  }

  def "SQL Server append comment when getting generated keys"() {
    setup:
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeUpdate(query, 1)

    then:
    assert statement.sql == "${query} /*${serviceInjection}*/"
  }
}

class SQLServerAppendInjectionForkedTest extends InjectionForkedTest {
  def "SQL Server append comment when configured to do so"() {
    setup:
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_ALWAYS_APPEND_SQL_COMMENT, "true")
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeUpdate(query)

    then:
    assert statement.sql == "${query} /*${serviceInjection}*/"
  }
}

/**
 * A muted pool check sets no context_info, so the session keeps whatever the last traced query on
 * the connection set; DBM can attribute the check to that query's trace. Clearing it would cost a
 * round trip on every check. This pins the current behavior.
 */
class SQLServerMutedContextInfoForkedTest extends InjectionForkedTest {
  def "a muted check leaves the session's context_info as the last traced query set it"() {
    setup:
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when: "a traced query, then a muted one, on the same connection"
    TraceUtils.runUnderTrace("parent") {
      (connection.createStatement() as TestStatement).executeQuery(query)
    }
    def scope = AgentTracer.activateSpan(AgentTracer.blackholeSpan())
    try {
      (connection.createStatement() as TestStatement).executeQuery(query)
    } finally {
      scope.close()
    }
    TEST_WRITER.waitForTraces(1)

    then: "only the traced query set context_info"
    TEST_WRITER.flatten().count { it.resourceName.toString() == "set context_info ?" } == 1
  }
}

/**
 * mssql-jdbc translates JDBC escapes when it prepares a statement, so a connection that isn't
 * connected to a server shows the SQL the driver would send.
 */
class SQLServerStatementHashForkedTest extends InjectionForkedTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    // no context_info statement, which needs a server
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "service")
    injectSysConfig(TraceInstrumentationConfig.TRACE_CAPTURE_QUERY_PARAMETERS, "true")
  }

  def "mssql-jdbc #method gives a statement hash only when it sends the comment: #sql"() {
    setup:
    def connection = unconnectedSqlServerConnection()

    when:
    def statement = connection."$method"(sql)
    try {
      statement.execute()
    } catch (Exception ignored) {
      // no server: the span is still reported
    }
    TEST_WRITER.waitForTraces(1)
    def statementHash = TEST_WRITER.flatten().find { it.spanType == DDSpanTypes.SQL }.getTag("_dd.dbm.statement_hash")

    then:
    def sentSql = sentSql(statement)
    sentSql.startsWith(sentStart)
    if (hashed) {
      assert statementHash != null
      assert sentSql.contains("ddsth='${statementHash}'")
    } else {
      // the driver drops the text after a call escape, where the comment is appended
      assert statementHash == null
      assert !sentSql.contains("ddsth=")
    }

    where:
    method             | sql                                 | sentStart                           | hashed
    "prepareStatement" | "SELECT * FROM orders WHERE id = ?" | "SELECT * FROM orders WHERE id = ?" | true
    "prepareCall"      | "EXEC dbo.get_order ?"              | "EXEC dbo.get_order ?"              | true
    "prepareCall"      | "{call dbo.get_order(?)}"           | "EXEC dbo.get_order ?"              | false
    "prepareCall"      | " {? = call dbo.get_total(?)}"      | "EXEC ? = dbo.get_total ?"          | false
    "prepareStatement" | "{call dbo.get_order(?)}"           | "EXEC dbo.get_order ?"              | false
  }

  /** A mssql-jdbc connection that prepares statements without a server, and fails to execute them. */
  static Connection unconnectedSqlServerConnection() {
    def constructor = SQLServerConnection.getDeclaredConstructor(String)
    constructor.accessible = true
    def connection = constructor.newInstance("SQLServerStatementHashForkedTest")
    def properties = new Properties()
    properties.setProperty("serverName", "localhost")
    properties.setProperty("databaseName", "testdb")
    setField(connection, "activeConnectionProperties", properties)
    setField(connection, "responseBuffering", "adaptive")
    setField(connection, "columnEncryptionSetting", "Disabled")
    setField(connection, "state", Enum.valueOf(SQLServerConnection.getDeclaredField("state").type, "Opened"))
    return connection
  }

  static String sentSql(statement) {
    def field = SQLServerPreparedStatement.getDeclaredField("userSQL")
    field.accessible = true
    return field.get(statement)
  }

  static void setField(SQLServerConnection connection, String name, value) {
    def field = SQLServerConnection.getDeclaredField(name)
    field.accessible = true
    field.set(connection, value)
  }
}
