package datadog.trace.instrumentation.jdbc;

import static datadog.trace.api.Config.DBM_PROPAGATION_MODE_DYNAMIC_SERVICE;
import static datadog.trace.api.Config.DBM_PROPAGATION_MODE_FULL;
import static datadog.trace.api.Config.DBM_PROPAGATION_MODE_STATIC;
import static datadog.trace.api.KnownTags.COMPONENT;
import static datadog.trace.api.KnownTags.DB_OPERATION;
import static datadog.trace.api.KnownTags.DB_POOL_NAME;
import static datadog.trace.api.KnownTags.DB_SCHEMA;
import static datadog.trace.api.KnownTags.DB_WAREHOUSE;
import static datadog.trace.api.KnownTags.DD_DBM_STATEMENT_HASH;
import static datadog.trace.api.KnownTags.DD_DBM_TRACE_INJECTED;
import static datadog.trace.api.KnownTags.DD_INSTRUMENTATION_TIME_MS;
import static datadog.trace.api.KnownTags.DD_PROPAGATED_HASH;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;

import datadog.context.ContextScope;
import datadog.trace.api.BaseHash;
import datadog.trace.api.Config;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.TraceConfig;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.api.propagation.W3CTraceParent;
import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.BlackHoleSpan;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.dbm.SQLCommenter;
import datadog.trace.bootstrap.instrumentation.decorator.DatabaseClientDecorator;
import datadog.trace.bootstrap.instrumentation.jdbc.DBInfo;
import datadog.trace.bootstrap.instrumentation.jdbc.DBQueryInfo;
import datadog.trace.bootstrap.instrumentation.jdbc.JDBCConnectionContext;
import datadog.trace.bootstrap.instrumentation.jdbc.JDBCConnectionUrlParser;
import datadog.trace.util.ClassLatch;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.ClientInfoStatus;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JDBCDecorator extends DatabaseClientDecorator<DBInfo> {

  private static final Logger log = LoggerFactory.getLogger(JDBCDecorator.class);

  /** Old drivers and pool proxies may not implement getClientInfo at all. */
  private static final ClassLatch<Connection, Properties, SQLException> CLIENT_INFO_LATCH =
      new ClassLatch<Connection, Properties, SQLException>() {
        @Override
        protected Properties apply(Connection connection) throws SQLException {
          return handleAbstractMethod(connection, "getClientInfo", Connection::getClientInfo);
        }
      };

  public static final JDBCDecorator DECORATE = new JDBCDecorator();
  public static final CharSequence JAVA_JDBC = UTF8BytesString.create("java-jdbc");
  public static final CharSequence DATABASE_QUERY = UTF8BytesString.create("database.query");
  private static final UTF8BytesString DB_QUERY = UTF8BytesString.create("DB Query");
  private static final UTF8BytesString JDBC_STATEMENT =
      UTF8BytesString.create("java-jdbc-statement");
  private static final UTF8BytesString JDBC_PREPARED_STATEMENT =
      UTF8BytesString.create("java-jdbc-prepared_statement");
  private static final String DEFAULT_SERVICE_NAME =
      SpanNaming.instance().namingSchema().database().service("jdbc");

  public static final String DD_INSTRUMENTATION_PREFIX = "_DD_";
  public static final String DD_ORACLE_SERVICE_HASH_PREFIX = "_DD_DDSH:";
  private static final String ORACLE_ACTION_CLIENT_INFO = "OCSID.ACTION";

  public static final String DBM_PROPAGATION_MODE = Config.get().getDbmPropagationMode();
  private static final boolean DBM_INJECT_SQL_BASE_HASH = Config.get().isDbmInjectSqlBaseHash();
  private static final boolean PROPAGATE_PROCESS_TAGS =
      Config.get().isExperimentalPropagateProcessTagsEnabled();
  // the statement hash is only computed for the captured parameters
  public static final boolean CAPTURE_QUERY_PARAMETERS =
      InstrumenterConfig.get().isCaptureQueryParameters();
  public static final boolean INJECT_COMMENT =
      DBM_PROPAGATION_MODE.equals(DBM_PROPAGATION_MODE_FULL)
          || DBM_PROPAGATION_MODE.equals(DBM_PROPAGATION_MODE_STATIC)
          || DBM_PROPAGATION_MODE.equals(DBM_PROPAGATION_MODE_DYNAMIC_SERVICE);
  private static final boolean INJECT_TRACE_CONTEXT =
      DBM_PROPAGATION_MODE.equals(DBM_PROPAGATION_MODE_FULL);
  private static final boolean INJECT_ORACLE_SERVICE_HASH_ACTION =
      DBM_PROPAGATION_MODE.equals(DBM_PROPAGATION_MODE_DYNAMIC_SERVICE)
          && PROPAGATE_PROCESS_TAGS
          && Config.get().isDbmPropagationOracleActionOnlyEnabled();
  public static final boolean DBM_TRACE_PREPARED_STATEMENTS =
      Config.get().isDbmTracePreparedStatements();
  public static final boolean DBM_ALWAYS_APPEND_SQL_COMMENT =
      Config.get().isDbmAlwaysAppendSqlComment();
  public static final boolean FETCH_DB_METADATA_ON_CONNECT =
      Config.get().isDbMetadataFetchingOnConnectEnabled();
  private static final boolean FETCH_DB_METADATA_ON_QUERY =
      Config.get().isDbMetadataFetchingOnQueryEnabled();

  private volatile boolean warnedAboutDBMPropagationMode = false; // to log a warning only once
  private volatile boolean loggedInjectionError = false;

  public static void logMissingQueryInfo(Statement statement) throws SQLException {
    if (log.isDebugEnabled()) {
      log.debug(
          "No query info in {} with {}",
          statement.getClass(),
          statement.getConnection().getClass());
    }
  }

  public static void logQueryInfoInjection(
      Connection connection, Statement statement, DBQueryInfo info) {
    if (log.isDebugEnabled()) {
      log.debug(
          "injected {} into {} from {}",
          info.getSql(),
          statement.getClass(),
          connection.getClass());
    }
  }

  public static void logSQLException(SQLException ex) {
    if (log.isDebugEnabled()) {
      log.debug("JDBC instrumentation error", ex);
    }
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"jdbc"};
  }

  @Override
  protected String service() {
    return DEFAULT_SERVICE_NAME; // Overridden by onConnection
  }

  @Override
  protected CharSequence component() {
    return JAVA_JDBC; // Overridden by onStatement and onPreparedStatement
  }

  @Override
  protected CharSequence spanType() {
    return InternalSpanTypes.SQL;
  }

  @Override
  protected String dbType() {
    return "jdbc";
  }

  @Override
  protected String dbUser(final DBInfo info) {
    return info.getUser();
  }

  @Override
  protected String dbInstance(final DBInfo info) {
    if (info.getInstance() != null) {
      return info.getInstance();
    } else {
      return info.getDb();
    }
  }

  @Override
  protected String dbHostname(final DBInfo info) {
    return info.getHost();
  }

  private void setTagIfPresent(final AgentSpan span, final long tagId, final String value) {
    if (value != null && !value.isEmpty()) {
      span.setTag(tagId, value);
    }
  }

  public void onConnection(final AgentSpan span, final JDBCConnectionContext connectionContext) {
    final DBInfo dbInfo = connectionContext.getDbInfo();
    if (dbInfo != null) {
      processDatabaseType(span, dbInfo.getType());

      setTagIfPresent(span, DB_WAREHOUSE, dbInfo.getWarehouse());
      setTagIfPresent(span, DB_SCHEMA, dbInfo.getSchema());
      setTagIfPresent(span, DB_POOL_NAME, connectionContext.getPoolName());
      span.setTagsFrom(dbInfo.getRdsEndpoint());
    }
    super.onConnection(span, dbInfo);
  }

  public static JDBCConnectionContext parseConnectionContext(
      final Connection connection, ContextStore<Connection, JDBCConnectionContext> contextStore) {
    if (connection == null) {
      return JDBCConnectionContext.DEFAULT;
    }
    JDBCConnectionContext connectionContext = contextStore.get(connection);
    /*
     * Logic to get the DBInfo from a JDBC Connection, if the connection was not created via
     * Driver.connect, or it has never seen before, the connectionInfo map will return null and will
     * attempt to extract DBInfo from the connection. If the DBInfo can't be extracted, then the
     * connection will be stored with the DEFAULT DBInfo as the value in the connectionInfo map to
     * avoid retry overhead.
     */
    {
      if (connectionContext == null) {
        // first look for injected connection context in wrapped delegates
        Connection conn = connection;
        Set<Connection> connections = new HashSet<>();
        connections.add(conn);
        try {
          while (connectionContext == null) {
            Connection delegate = conn.unwrap(Connection.class);
            if (delegate == null || !connections.add(delegate)) {
              // cycle detected, stop looking
              break;
            }
            connectionContext = contextStore.get(delegate);
            conn = delegate;
          }
        } catch (Throwable ignore) {
        }
        if (connectionContext == null) {
          // couldn't find DBInfo from a previous call anywhere, so we try to fetch it from the DB
          connectionContext = new JDBCConnectionContext(parseDBInfoFromConnection(connection));
        }
        // store the context on the outermost connection instance to avoid future searches
        contextStore.put(connection, connectionContext);
      }
    }
    return connectionContext;
  }

  /**
   * The DB service for a statement's SQL comment when the span doesn't carry one: Oracle, which
   * needs its instance-based name, and a muted pool check, whose {@code BlackHoleSpan} has no
   * service name. It's the service the span would have had, service mapping included.
   */
  public String commentDbService(final AgentSpan span, final DBInfo dbInfo) {
    String service;
    if (!"oracle".equals(dbInfo.getType())
        && dbInfo.getHost() != null
        && Config.get().isDbClientSplitByHost()) {
      service = dbInfo.getHost();
    } else {
      service = getDbService(dbInfo);
    }
    if (service == null && span instanceof BlackHoleSpan) {
      // under naming schema v1 a database span has no service of its own and inherits its
      // parent's; a muted check has no real parent, so use the application's, as a traced query
      // outside a request would
      service = Config.get().getServiceName();
    }
    if (service == null) {
      return null;
    }
    // a black-hole span carries a no-op config, without the service mapping
    TraceConfig config = span instanceof BlackHoleSpan ? traceConfig() : traceConfig(span);
    return config.getServiceMapping().getOrDefault(service, service);
  }

  public String getDbService(final DBInfo dbInfo) {
    if (null == dbInfo) {
      return null;
    }
    // For Oracle, the URL parser sets instance (SID/service name) but never db.
    // Without this, dddbs defaults to the generic type string "oracle" which breaks
    // DBM trace correlation. Other databases (e.g. SQL Server) rely on the type-based
    // service name for DBM correlation and must not be changed here.
    if ("oracle".equals(dbInfo.getType()) && dbInfo.getInstance() != null) {
      String service = dbClientService(dbInfo.getInstance());
      return service != null ? service : dbInfo.getInstance();
    }
    return dbService(dbInfo.getType(), dbInstance(dbInfo));
  }

  public static DBInfo parseDBInfoFromConnection(final Connection connection) {
    if (connection == null || !FETCH_DB_METADATA_ON_QUERY) {
      // we can log here, but it risks to be too verbose
      return DBInfo.DEFAULT;
    }
    DBInfo dbInfo;
    try {
      final DatabaseMetaData metaData = connection.getMetaData();
      final String url;
      if (metaData != null && (url = metaData.getURL()) != null) {
        Properties clientInfo = null;
        try {
          clientInfo = CLIENT_INFO_LATCH.tryApply(connection);
        } catch (final Throwable ex) {
          // getClientInfo can fail in many ways (old drivers, pool proxies, test doubles), and we
          // can still extract info from the url alone
          log.debug(LogCollector.EXCLUDE_TELEMETRY, "Could not get client info from DB", ex);
        }
        dbInfo = JDBCConnectionUrlParser.extractDBInfo(url, clientInfo);
      } else {
        dbInfo = DBInfo.DEFAULT;
      }
    } catch (final Throwable se) {
      log.debug("Could not get metadata from DB", se);
      dbInfo = DBInfo.DEFAULT;
    }
    return dbInfo;
  }

  public void onStatement(AgentSpan span, final String statement) {
    onRawStatement(span, statement);
    DBQueryInfo dbQueryInfo = DBQueryInfo.ofStatement(statement);
    withQueryInfo(span, dbQueryInfo, JDBC_STATEMENT);
  }

  public void onPreparedStatement(AgentSpan span, DBQueryInfo dbQueryInfo) {
    withQueryInfo(span, dbQueryInfo, JDBC_PREPARED_STATEMENT);
  }

  /** Whether the span was started for a prepared statement execution. */
  public static boolean isPreparedStatementSpan(AgentSpan span) {
    return JDBC_PREPARED_STATEMENT.equals(span.spanContext().getIntegrationName());
  }

  /**
   * Sets the base hash tag on the span if DBM hash injection is enabled. This is necessary so that
   * the span (tags) and the query can be matched in the backend.
   */
  public void withBaseHash(AgentSpan span, DBInfo dbInfo, String oracleServiceHash) {
    if (INJECT_COMMENT && DBM_INJECT_SQL_BASE_HASH && PROPAGATE_PROCESS_TAGS) {
      final String baseHash =
          usesOracleServiceHashAction(dbInfo) ? oracleServiceHash : BaseHash.getBaseHashStr();
      if (baseHash != null) {
        span.setTag(DD_PROPAGATED_HASH, baseHash);
      }
    }
  }

  /**
   * Whether the database receives the comment injected in {@code sql} when the connection prepares
   * it with {@code method}, so that the comment can carry the statement hash.
   */
  public static boolean sendsSqlComment(DBInfo dbInfo, String method, String sql) {
    if ("jtds".equals(dbInfo.getType())) {
      // jTDS sends most procedure calls as RPCs, with the procedure name but without the SQL text
      // and its comment
      return !"prepareCall".equals(method);
    }
    if ("sqlserver".equals(dbInfo.getType()) && null != sql) {
      // mssql-jdbc rewrites a JDBC call escape that starts the statement, like "{call p(?)}", to
      // "EXEC p ?" without the text after the escape, where the comment is appended. Any
      // statement starting with an escape is left without a hash; the escapes inside a statement,
      // like "{fn ...}", keep the comment.
      int i = 0;
      while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
        i++;
      }
      return i == sql.length() || sql.charAt(i) != '{';
    }
    return true;
  }

  /**
   * Sets the statement hash injected in the comment of the prepared statement, so that the
   * parameters captured on the span can be matched to the query in the backend.
   */
  public void withStatementHash(AgentSpan span, DBInfo dbInfo, DBQueryInfo queryInfo) {
    if (CAPTURE_QUERY_PARAMETERS && shouldInjectSqlComment(dbInfo)) {
      // computed when the prepare injected the comment: executions never hash
      final String statementHash = queryInfo.getStatementHash();
      if (statementHash != null) {
        span.setTag(DD_DBM_STATEMENT_HASH, statementHash);
      }
    }
  }

  private void withQueryInfo(AgentSpan span, DBQueryInfo info, CharSequence component) {
    if (null != info) {
      span.setResourceName(info.getSql());
      span.setTag(DB_OPERATION, info.getOperation());
    } else {
      span.setResourceName(DB_QUERY);
    }
    span.spanContext().setIntegrationName(component);
    span.setTag(COMPONENT, component);
  }

  public boolean isOracle(final DBInfo dbInfo) {
    return "oracle".equals(dbInfo.getType());
  }

  public boolean isPostgres(final DBInfo dbInfo) {
    return dbInfo.getType().startsWith("postgres");
  }

  public boolean isSqlServer(final DBInfo dbInfo) {
    return "sqlserver".equals(dbInfo.getType());
  }

  public boolean shouldInjectSqlComment(final DBInfo dbInfo) {
    return INJECT_COMMENT && !usesOracleServiceHashAction(dbInfo);
  }

  private boolean usesOracleServiceHashAction(final DBInfo dbInfo) {
    return INJECT_ORACLE_SERVICE_HASH_ACTION && isOracle(dbInfo);
  }

  /**
   * Sets the dynamic service hash in {@code v$session.action} once per Oracle session and hash.
   *
   * @return the hash in ACTION, or {@code null} if ACTION propagation is disabled or failed
   */
  public String setServiceHashAction(
      Connection connection, JDBCConnectionContext connectionContext) {
    if (!usesOracleServiceHashAction(connectionContext.getDbInfo())) {
      return null;
    }

    String baseHash = BaseHash.getBaseHashStr();
    if (baseHash == null) {
      return null;
    }
    if (!connectionContext.shouldSetOracleServiceHash(baseHash)) {
      return connectionContext.isOracleServiceHashSet(baseHash) ? baseHash : null;
    }
    synchronized (connectionContext) {
      // Re-read after taking the lock so a waiting query does not restore a stale process hash.
      baseHash = BaseHash.getBaseHashStr();
      if (baseHash == null) {
        return null;
      }
      if (!connectionContext.shouldSetOracleServiceHash(baseHash)) {
        return connectionContext.isOracleServiceHashSet(baseHash) ? baseHash : null;
      }
      try {
        connection.setClientInfo(
            ORACLE_ACTION_CLIENT_INFO, DD_ORACLE_SERVICE_HASH_PREFIX + baseHash);
        connectionContext.markOracleServiceHashSet(baseHash);
        return baseHash;
      } catch (Throwable e) {
        if (isUnsupportedOracleAction(e)) {
          connectionContext.markOracleServiceActionUnsupported();
        }
        logInjectionErrorOnce("service hash action", e);
        return null;
      }
    }
  }

  private static boolean isUnsupportedOracleAction(Throwable error) {
    if (error instanceof UnsupportedOperationException || error instanceof AbstractMethodError) {
      return true;
    }
    if (error instanceof SQLClientInfoException) {
      final SQLClientInfoException clientInfoException = (SQLClientInfoException) error;
      return clientInfoException.getFailedProperties() != null
          && ClientInfoStatus.REASON_UNKNOWN_PROPERTY.equals(
              clientInfoException.getFailedProperties().get(ORACLE_ACTION_CLIENT_INFO));
    }
    return false;
  }

  /**
   * Executes `connection.setClientInfo("OCSID.ACTION", traceContext)` statement on the Oracle DB to
   * set the trace parent in `v$session.action`. This is used because it isn't possible to propagate
   * trace parent with the comment.
   *
   * @param span The span of the instrumented statement
   * @param connection The same connection as the one that will be used for the actual statement
   */
  public void setAction(AgentSpan span, Connection connection) {
    try {

      Integer priority = span.forceSamplingDecision();
      if (priority == null) {
        return;
      }
      final String traceContext = DD_INSTRUMENTATION_PREFIX + W3CTraceParent.from(span);

      connection.setClientInfo("OCSID.ACTION", traceContext);

      span.setTag(DD_DBM_TRACE_INJECTED, true);
    } catch (Throwable e) {
      logInjectionErrorOnce("action", e);
      DECORATE.onError(span, e);
    }
  }

  /**
   * Executes a `SET CONTEXT_INFO` statement on the DB with the active trace ID and the given span
   * ID. This context will be "attached" to future queries on the same connection. See <a
   * href="https://learn.microsoft.com/fr-fr/sql/t-sql/functions/context-info-transact-sql">MSSQL
   * doc</a>. This is to be used where injecting trace and span in the comments with {@link
   * SQLCommenter#inject} is not possible or convenient.
   *
   * <p>Upsides: still "visible" in sub-queries, does not bust caches based on full query text
   * Downsides: takes time.
   *
   * @param connection The same connection as the one that will be used for the actual statement
   * @param connectionContext metadata and state for the instrumented connection
   * @return spanID pre-created spanID
   */
  public long setContextInfo(Connection connection, JDBCConnectionContext connectionContext) {
    final byte VERSION = 0;
    final long spanID = Config.get().getIdGenerationStrategy().generateSpanId();
    // potentially get build span like here
    AgentSpan instrumentationSpan =
        AgentTracer.get()
            .singleSpanBuilder("java-jdbc", "set context_info")
            .withTag("dd.instrumentation", true)
            .start();
    DECORATE.afterStart(instrumentationSpan);
    DECORATE.onConnection(instrumentationSpan, connectionContext);
    try (ContextScope scope = activateSpan(instrumentationSpan)) {
      final Integer priority = instrumentationSpan.forceSamplingDecision();
      if (priority == null) {
        // no trace to correlate with, e.g. tracing is muted for this call
        return spanID;
      }
      final byte samplingDecision = (byte) (priority > 0 ? 1 : 0);
      final byte versionAndSamplingDecision =
          (byte) ((VERSION << 4) & 0b11110000 | samplingDecision & 0b00000001);

      ByteBuffer byteBuffer = ByteBuffer.allocate(1 + 3 * Long.BYTES);
      byteBuffer.order(ByteOrder.BIG_ENDIAN);

      byteBuffer.put(versionAndSamplingDecision);
      byteBuffer.putLong(spanID);
      final DDTraceId traceId = instrumentationSpan.getTraceId();
      byteBuffer.putLong(traceId.toHighOrderLong());
      byteBuffer.putLong(traceId.toLong());
      final byte[] contextInfo = byteBuffer.array();
      String instrumentationSql = "set context_info ?";
      try (PreparedStatement instrumentationStatement =
          connection.prepareStatement(instrumentationSql)) {
        instrumentationStatement.setBytes(1, contextInfo);
        DECORATE.onStatement(instrumentationSpan, instrumentationSql);
        instrumentationStatement.execute();
      } catch (SQLException e) {
        throw e;
      }
    } catch (Exception e) {
      logInjectionErrorOnce("context_info", e);
      DECORATE.onError(instrumentationSpan, e);
    } finally {
      instrumentationSpan.finish();
    }
    return spanID;
  }

  /**
   * Executes `SET application_name` statement on the Postgres DB to set the trace parent in
   * `pg_stat_activity.application_name`. This is used for prepared statements where it isn't
   * possible to propagate trace parent with the comment. Downside: makes an additional round trip
   * to the database.
   *
   * @param span The span of the instrumented statement
   * @param connection The same connection as the one that will be used for the actual statement
   */
  public void setApplicationName(AgentSpan span, Connection connection) {
    final long startTime = System.currentTimeMillis();
    try {

      Integer priority = span.forceSamplingDecision();
      if (priority == null) {
        return;
      }
      final String traceParent = W3CTraceParent.from(span);
      final String traceContext = "_DD_" + traceParent;

      connection.setClientInfo("ApplicationName", traceContext);
    } catch (Throwable e) {
      logInjectionErrorOnce("application_name", e);
      DECORATE.onError(span, e);
    } finally {
      span.setTag(DD_DBM_TRACE_INJECTED, true);
      final long elapsed = System.currentTimeMillis() - startTime;
      span.setTag(DD_INSTRUMENTATION_TIME_MS, elapsed);
    }
  }

  @Override
  protected void postProcessServiceAndOperationName(
      AgentSpan span, DatabaseClientDecorator.NamingEntry namingEntry) {
    if (namingEntry.getService() != null) {
      span.setServiceName(namingEntry.getService(), component());
    }
    span.setOperationName(namingEntry.getOperation());
  }

  public boolean shouldInjectTraceContext(DBInfo dbInfo) {
    if (INJECT_TRACE_CONTEXT && !dbInfo.getFullPropagationSupport()) {
      if (!warnedAboutDBMPropagationMode) {
        log.warn(
            "Using DBM_PROPAGATION_MODE in 'full' mode is not supported for {}. "
                + "See https://docs.datadoghq.com/database_monitoring/connect_dbm_and_apm/ for more info.",
            dbInfo.getType());
        warnedAboutDBMPropagationMode = true;
      }
      return false;
    }
    return INJECT_TRACE_CONTEXT;
  }

  private void logInjectionErrorOnce(String vessel, Throwable t) {
    if (!loggedInjectionError) {
      loggedInjectionError = true;
      log.warn(
          LogCollector.EXCLUDE_TELEMETRY, // nothing we can do on our side about this
          "Failed to set extra DBM data in {}. "
              + "To disable this behavior, set trace_prepared_statements to 'false'. "
              + "See https://docs.datadoghq.com/database_monitoring/connect_dbm_and_apm/ for more info. "
              + "Will not log again for this kind of error.\n{}",
          vessel,
          t);
    }
  }
}
