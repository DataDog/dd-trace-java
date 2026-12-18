import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.api.config.TraceInstrumentationConfig
import test.TestConnection
import test.TestDatabaseMetaData
import test.TestStatement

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
  def "SQL Server injects comment into JDBC escape arguments for #sql"() {
    setup:
    def connection = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:microsoft:sqlserver://localhost:1433;DatabaseName=testdb;")
    connection.setMetaData(metadata)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.execute(sql)

    then:
    assert statement.sql == expected.replace("<comment>", "/*${serviceInjection}*/")

    where:
    sql                                     | expected
    "{call dbo.get_user_widgets(1)}"         | "{call dbo.get_user_widgets(1 <comment>)}"
    "{ call dbo.get_user_widgets(1) }"       | "{ call dbo.get_user_widgets(1 <comment>) }"
    "{? = call dbo.get_user_widgets(1)}"     | "{? = call dbo.get_user_widgets(1 <comment>)}"
    " \t{call dbo.get_user_widgets(1)}"       | " \t{call dbo.get_user_widgets(1 <comment>)}"
    "{call dbo.get_user_widgets()}"          | "{call dbo.get_user_widgets( <comment>)}"
    "{call dbo.get_user_widgets}"            | "{call dbo.get_user_widgets(<comment>)}"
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

class SQLServerServiceInjectionForkedTest extends SQLServerInjectionForkedTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "service")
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
