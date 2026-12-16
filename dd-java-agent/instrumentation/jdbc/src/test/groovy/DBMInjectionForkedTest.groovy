import datadog.trace.agent.test.InstrumentationSpecification
import datadog.trace.api.BaseHash
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.ProcessTags
import datadog.trace.api.config.TraceInstrumentationConfig
import datadog.trace.api.config.TracerConfig
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.bootstrap.instrumentation.api.Tags
import test.TestCallableStatement
import test.TestConnection
import test.TestDatabaseMetaData
import test.TestPreparedStatement
import test.TestStatement

abstract class InjectionTest extends InstrumentationSpecification {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()

    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "full")
    // to check that we use the remapped service name in dddbs
    injectSysConfig("service.name", "my_service_name")
    injectSysConfig(TracerConfig.SERVICE_MAPPING, "testdb:remapped_testdb")
    injectSysConfig("dd.trace.jdbc.prepared.statement.class.name", "test.TestPreparedStatement")
    injectSysConfig("dd.trace.jdbc.connection.class.name", "test.TestConnection")
  }

  static query = "SELECT 1"
  static serviceInjection = "ddps='my_service_name',dddbs='remapped_testdb',ddh='localhost'"
  static final String STATEMENT_HASH_TAG = "_dd.dbm.statement_hash"
}

class DBMInjectionForkedTest extends InjectionTest {
  def "prepared stmt"() {
    setup:
    def connection = new TestConnection(false)

    when:
    def statement = connection.prepareStatement(query) as TestPreparedStatement
    statement.execute()

    then:
    // even in full propagation mode, we cannot inject trace info in prepared statements
    assert statement.sql == "/*${serviceInjection}*/ ${query}"
    // the statement hash is only set when query parameters are captured
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().every { it.getTag(STATEMENT_HASH_TAG) == null }
  }

  def "single query"() {
    setup:
    def connection = new TestConnection(false)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeQuery(query)

    then:
    assert statement.sql == "/*${serviceInjection},traceparent='00-00000000000000000000000000000004-0000000000000003-01'*/ ${query}"
  }
}

class DBMStatementHashInjectionForkedTest extends InjectionTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(TraceInstrumentationConfig.TRACE_CAPTURE_QUERY_PARAMETERS, "true")
  }

  // hashes from DBQueryInfoTest
  static preparedQuery = "SELECT * FROM orders WHERE id = ?"
  static preparedQueryHash = "-3794175747871737656"

  def "prepared stmt comment and span have the same statement hash"() {
    setup:
    def connection = new TestConnection(false)

    when:
    def statement = connection.prepareStatement(preparedQuery) as TestPreparedStatement
    statement.execute()

    then:
    assert statement.sql == "/*${serviceInjection},ddsth='${preparedQueryHash}'*/ ${preparedQuery}"
    assertTraces(1) {
      trace(1) {
        span {
          spanType DDSpanTypes.SQL
          tags(false) {
            "$STATEMENT_HASH_TAG" preparedQueryHash
          }
        }
      }
    }
  }

  def "callable stmt comment and span have the same statement hash"() {
    setup:
    def connection = new TestConnection(false)
    def call = "{call get_order(?)}"
    def callHash = "-7646784345372263678"

    when:
    def statement = connection.prepareCall(call) as TestCallableStatement
    statement.execute()

    then:
    assert statement.sql == "/*${serviceInjection},ddsth='${callHash}'*/ ${call}"
    assertTraces(1) {
      trace(1) {
        span {
          spanType DDSpanTypes.SQL
          tags(false) {
            "$STATEMENT_HASH_TAG" callHash
          }
        }
      }
    }
  }

  def "prepared stmt that already has a comment has no statement hash"() {
    setup:
    def connection = new TestConnection(false)
    def commented = "/*ddsth='1'*/ ${preparedQuery}"

    when:
    def statement = connection.prepareStatement(commented) as TestPreparedStatement
    statement.execute()

    then:
    assert statement.sql == commented
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().every { it.getTag(STATEMENT_HASH_TAG) == null }
  }

  def "prepared stmt whose values can't be told apart has no statement hash"() {
    setup:
    def connection = new TestConnection(false)
    // a backslash escapes the quote in MySQL, but not in standard SQL
    def escaped = "SELECT * FROM orders WHERE note = 'it\\'s' AND id = ?"

    when:
    def statement = connection.prepareStatement(escaped) as TestPreparedStatement
    statement.execute()

    then:
    assert statement.sql == "/*${serviceInjection}*/ ${escaped}"
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().every { it.getTag(STATEMENT_HASH_TAG) == null }
  }

  def "prepared stmt hash follows the quoting of the database"() {
    setup:
    def postgres = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:postgresql://localhost:5432/testdb")
    postgres.setMetaData(metadata)
    // an identifier in Postgres, kept in the hash: the hash of the SQL itself
    def quoted = 'SELECT * FROM "orders" WHERE id = ?'
    def quotedHash = "7058845556009519934"

    when:
    def statement = postgres.prepareStatement(quoted) as TestPreparedStatement
    statement.execute()

    then:
    assert statement.sql.contains("ddsth='${quotedHash}'")
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().find { it.getTag(STATEMENT_HASH_TAG) != null }.getTag(STATEMENT_HASH_TAG) == quotedHash
  }

  def "stmt whose comment is skipped has no statement hash, even when the same SQL got one"() {
    setup:
    def call = "{call get_order(?)}"
    def postgres = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:postgresql://localhost:5432/testdb")
    postgres.setMetaData(metadata)

    when:
    // the comment and hash are injected on this connection
    (new TestConnection(false).prepareCall(call) as TestCallableStatement).execute()
    def statement = postgres.prepareCall(call) as TestCallableStatement
    statement.execute()

    then:
    // Postgres JDBC escapes can't have a comment
    assert statement.sql == call
    TEST_WRITER.waitForTraces(2)
    def spans = TEST_WRITER.flatten()
    assert spans.count { it.getTag(STATEMENT_HASH_TAG) != null } == 1
    assert spans.find { it.getTag(Tags.DB_TYPE) == "postgresql" }.getTag(STATEMENT_HASH_TAG) == null
  }

  def "callable stmt on jTDS has no statement hash, since jTDS sends calls without their comment"() {
    setup:
    def call = "{call get_order(?)}"
    def jtds = new TestConnection(false)
    def metadata = new TestDatabaseMetaData()
    metadata.setURL("jdbc:jtds:sqlserver://localhost:1433/testdb")
    jtds.setMetaData(metadata)

    when:
    def statement = jtds.prepareCall(call) as TestCallableStatement
    statement.execute()

    then:
    assert statement.sql.contains("ddps=")
    assert !statement.sql.contains("ddsth=")
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().every { it.getTag(STATEMENT_HASH_TAG) == null }
  }

  def "single query has no statement hash"() {
    setup:
    def connection = new TestConnection(false)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeQuery(preparedQuery)

    then:
    assert statement.sql.startsWith("/*${serviceInjection},traceparent=")
    assert !statement.sql.contains("ddsth=")
    TEST_WRITER.waitForTraces(1)
    assert TEST_WRITER.flatten().every { it.getTag(STATEMENT_HASH_TAG) == null }
  }
}

class DBMAppendInjectionForkedTest extends InjectionTest {
  def "append comment on prepared stmt"() {
    setup:
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_ALWAYS_APPEND_SQL_COMMENT, "true")
    def connection = new TestConnection(false)

    when:
    def statement = connection.prepareStatement(query) as TestPreparedStatement
    statement.execute()

    then:
    // even in full propagation mode, we cannot inject trace info in prepared statements
    assert statement.sql == "${query} /*${serviceInjection}*/"
  }

  def "append comment on single query"() {
    setup:
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_ALWAYS_APPEND_SQL_COMMENT, "true")
    def connection = new TestConnection(false)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeQuery(query)

    then:
    assert statement.sql == "${query} /*${serviceInjection},traceparent='00-00000000000000000000000000000004-0000000000000003-01'*/"
  }
}

class DBMDynamicServiceInjectionForkedTest extends InjectionTest {

  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    // override to dynamic_service (InjectionTest sets full)
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "dynamic_service")
  }

  def "dynamic_service injects comment with base hash but no traceparent"() {
    setup:
    ProcessTags.reset()
    BaseHash.updateBaseHash(123456789L)
    def connection = new TestConnection(false)

    when:
    def statement = connection.createStatement() as TestStatement
    statement.executeQuery(query)

    then:
    assert statement.sql.contains("ddps='my_service_name'")
    assert statement.sql.contains("dddbs='remapped_testdb'")
    assert statement.sql.contains("ddsh='123456789'")
    assert !statement.sql.contains("traceparent=")
    assertTraces(1) {
      trace(1) {
        span {
          spanType DDSpanTypes.SQL
          tags(false) {
            "$Tags.BASE_HASH" "123456789"
          }
        }
      }
    }
  }
}

class DBMBaseHashInjectionForkedTest extends InjectionTest {

  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_INJECT_SQL_BASEHASH, "true")
  }

  def "base hash tag is set on span and matches the one in the SQL comment"() {
    setup:
    ProcessTags.reset()
    BaseHash.updateBaseHash(123456789L)
    def connection = new TestConnection(false)

    when:
    def statement = connection.prepareStatement(query) as TestPreparedStatement
    statement.execute()

    then:
    // the same hash should be in the SQL comment
    assert statement.sql.contains("ddsh='123456789'")
    // and the base hash should be set on the jdbc span
    assertTraces(1) {
      trace(1) {
        span {
          spanType DDSpanTypes.SQL
          tags(false) {
            "$Tags.BASE_HASH" "123456789"
          }
        }
      }
    }
  }
}

/**
 * A muted pool liveness check runs its query under a black-hole span, which has no service name.
 * The DBM comment must still carry the DB service, as the span would have had.
 */
abstract class MutedInjectionTest extends InjectionTest {
  String executeMuted() {
    def connection = new TestConnection(false)
    def statement = connection.createStatement() as TestStatement
    def scope = AgentTracer.activateSpan(AgentTracer.blackholeSpan())
    try {
      statement.executeQuery(query)
    } finally {
      scope.close()
    }
    return statement.sql
  }
}

class DBMMutedFullInjectionForkedTest extends MutedInjectionTest {
  def "a muted statement keeps the DB service, without trace context"() {
    expect:
    executeMuted() == "/*${serviceInjection}*/ ${query}"
  }
}

class DBMMutedServiceInjectionForkedTest extends MutedInjectionTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "service")
  }

  def "a muted statement keeps the DB service in service mode"() {
    expect:
    executeMuted() == "/*${serviceInjection}*/ ${query}"
  }
}

/**
 * Under naming schema v1 a database span inherits its parent's service instead of getting one of
 * its own. A muted check's comment must still carry dddbs, matching a traced query's.
 */
class DBMMutedSchemaV1InjectionForkedTest extends MutedInjectionTest {
  @Override
  void configurePreAgent() {
    super.configurePreAgent()
    injectSysConfig(TraceInstrumentationConfig.DB_DBM_PROPAGATION_MODE_MODE, "service")
    injectSysConfig("trace.span.attribute.schema", "v1")
  }

  def "a muted statement's comment matches a traced one under schema v1"() {
    setup:
    def traced = new TestConnection(false).createStatement() as TestStatement
    traced.executeQuery(query)

    expect:
    traced.sql.contains("dddbs=")
    executeMuted() == traced.sql
  }
}
