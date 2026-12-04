package example;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.management.JMX;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.jdbc.Driver;
import software.amazon.jdbc.HikariPooledConnectionProvider;
import software.amazon.jdbc.PluginService;
import software.amazon.jdbc.plugin.readwritesplitting.UnifiedReadWriteSplittingPlugin;

/**
 * Read/write splitting with the internal connection pool ({@link HikariPooledConnectionProvider}).
 *
 * <p>One PostgreSQL server is reached under two host names: {@code localhost} plays the writer and {@code 127.0.0.1}
 * plays the reader, so each gets its own internal pool. Each pool holds at most one connection.
 */
@Testcontainers
class InitialWriterRetainedTest {
  private static final String WRITER = "localhost";
  private static final String READER = "127.0.0.1";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

  /** The two ways the wrapper offers to split reads from writes; both share UnifiedReadWriteSplittingPlugin. */
  enum Splitting {
    /** {@code srw}: fixed writer and reader endpoints, as used behind a proxy. */
    SRW {
      @Override
      String url(int port, String db) {
        return "jdbc:aws-wrapper:postgresql://" + WRITER + ":" + port + "/" + db
            + "?wrapperPlugins=srw"
            + "&srwWriteEndpoint=" + WRITER + ":" + port
            + "&srwReadEndpoint=" + READER + ":" + port
            // Both endpoints are the same server, so a role check would reject the "reader".
            + "&verifyNewSrwConnections=false";
      }
    },
    /** {@code readWriteSplitting}: the first host in the URL is the writer, the rest are readers. */
    READ_WRITE_SPLITTING {
      @Override
      String url(int port, String db) {
        return "jdbc:aws-wrapper:postgresql://" + WRITER + ":" + port + "," + READER + ":" + port + "/" + db
            + "?wrapperPlugins=readWriteSplitting"
            + "&wrapperDialect=pg"
            + "&singleWriterConnectionString=true";
      }
    };

    abstract String url(int port, String db);
  }

  private HikariPooledConnectionProvider provider;

  @BeforeEach
  void installInternalPool() {
    provider = new HikariPooledConnectionProvider(
        (hostSpec, props) -> {
          final HikariConfig config = new HikariConfig();
          config.setPoolName(poolName(hostSpec.getHost()));
          config.setRegisterMbeans(true);
          config.setMaximumPoolSize(1);
          config.setMinimumIdle(0);
          config.setConnectionTimeout(2_000);
          return config;
        },
        (hostSpec, props) -> props.getProperty("user"),
        // By default only RDS instance host names are pooled; pool every host here.
        (hostSpec, props) -> true,
        TimeUnit.MINUTES.toNanos(30),
        TimeUnit.MINUTES.toNanos(10));
    Driver.setCustomConnectionProvider(provider);
  }

  @AfterEach
  void removeInternalPool() {
    Driver.resetCustomConnectionProvider();
    provider.releaseResources();
  }

  /**
   * Expected: once the connection has switched to a reader, the writer connection it started on goes back to the
   * writer pool. Actual: it stays checked out.
   */
  @ParameterizedTest
  @EnumSource(Splitting.class)
  void switching_to_reader_returns_initial_writer_connection_to_pool(Splitting splitting) throws Exception {
    try (Connection connection = open(splitting)) {
      connection.setReadOnly(true);
      query(connection);
      assertEquals(READER, currentHost(connection), "now reading from the reader");

      assertEquals(0, activeConnections(WRITER), "writer connections still checked out");
    }
  }

  /**
   * Expected: while one connection reads from a reader, a second connection can use the writer. Actual: the second
   * connection waits for the pool's connection timeout and fails, because the first one still holds the only writer
   * connection.
   */
  @ParameterizedTest
  @EnumSource(Splitting.class)
  void second_connection_gets_writer_while_first_reads_from_reader(Splitting splitting) throws Exception {
    try (Connection first = open(splitting)) {
      first.setReadOnly(true);
      query(first);
      assertEquals(READER, currentHost(first), "first connection reads from the reader");

      try (Connection second = assertDoesNotThrow(() -> open(splitting), "second connection opens")) {
        query(second);
      }
    }
  }

  /**
   * Control, passes: a reader connection does go back to the reader pool when the connection switches back to the
   * writer. Only the initial writer connection is kept.
   */
  @ParameterizedTest
  @EnumSource(Splitting.class)
  void switching_back_to_writer_returns_reader_connection_to_pool(Splitting splitting) throws Exception {
    try (Connection connection = open(splitting)) {
      connection.setReadOnly(true);
      query(connection);
      assertEquals(1, activeConnections(READER), "reader connection in use");

      connection.setReadOnly(false);
      query(connection);
      assertEquals(WRITER, currentHost(connection), "back on the writer");

      assertEquals(0, activeConnections(READER), "reader connections still checked out");
    }
  }

  /**
   * Workaround, passes: marking the initial writer connection as pooled, as the plugin already does for writer
   * connections it opens itself, makes the switch to a reader return it.
   */
  @ParameterizedTest
  @EnumSource(Splitting.class)
  void marking_initial_writer_as_pooled_returns_it_to_pool(Splitting splitting) throws Exception {
    try (Connection connection = open(splitting)) {
      connection.unwrap(UnifiedReadWriteSplittingPlugin.class).markWriterFromPool(true);

      connection.setReadOnly(true);
      query(connection);
      assertEquals(READER, currentHost(connection), "now reading from the reader");

      assertEquals(0, activeConnections(WRITER), "writer connections still checked out");
    }
  }

  private static Connection open(Splitting splitting) throws SQLException {
    final Properties props = new Properties();
    props.setProperty("user", POSTGRES.getUsername());
    props.setProperty("password", POSTGRES.getPassword());
    return DriverManager.getConnection(splitting.url(POSTGRES.getFirstMappedPort(), POSTGRES.getDatabaseName()), props);
  }

  private static void query(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("select 1");
    }
  }

  private static String currentHost(Connection connection) throws SQLException {
    return connection.unwrap(PluginService.class).getCurrentHostSpec().getHost();
  }

  private static String poolName(String host) {
    return "pool-" + host;
  }

  /** Connections the internal pool for {@code host} has handed out and not yet had back. */
  private static int activeConnections(String host) throws MalformedObjectNameException {
    final ObjectName name = new ObjectName("com.zaxxer.hikari:type=Pool (" + poolName(host) + ")");
    return JMX.newMXBeanProxy(ManagementFactory.getPlatformMBeanServer(), name, HikariPoolMXBean.class)
        .getActiveConnections();
  }
}
