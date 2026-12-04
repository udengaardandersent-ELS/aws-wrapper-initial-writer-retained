# Read/write splitting keeps the initial writer connection checked out

Reproduction for the [AWS Advanced JDBC Wrapper](https://github.com/aws/aws-advanced-jdbc-wrapper), using plain JDBC, the wrapper's internal connection pool (`HikariPooledConnectionProvider`), PostgreSQL in Testcontainers, and JUnit 5.

With the internal pool, when a connection switches to a reader (`setReadOnly(true)`), the writer connection it was opened on stays checked out of the writer pool until the logical connection is closed. A connection that reads from a reader for a while therefore still holds a writer connection it doesn't use. Under load, that can exhaust the writer pool, and other connections then time out waiting for a writer.

This affects both `srw` and `readWriteSplitting`, because the code is in their shared base class `UnifiedReadWriteSplittingPlugin`. It reproduces on every release tested, 4.4.0 to 4.7.0. On `main`, `updateInternalConnectionInfo` has the same code as 4.7.0.

## Run

```
mvn test                            # wrapper 4.7.0
mvn test -Dwrapper.version=4.4.0    # another release
```

You need Java 17+ and Docker. The test runs one PostgreSQL server and reaches it under two host names: `localhost` acts as the writer and `127.0.0.1` as the reader, so each gets its own internal pool. Each pool holds at most one connection.

## Result (4.7.0)

Each test runs once with `srw` and once with `readWriteSplitting`.

| Test | Result |
|---|---|
| `switching_to_reader_returns_initial_writer_connection_to_pool` | **fails**: `writer connections still checked out ==> expected: <0> but was: <1>` |
| `second_connection_gets_writer_while_first_reads_from_reader` | **fails**: `SQLTransientConnectionException: pool-localhost - Connection is not available, request timed out after 2000ms (total=1, active=1, idle=0, waiting=0)` |
| `switching_back_to_writer_returns_reader_connection_to_pool` (control) | passes: reader connections *are* returned |
| `marking_initial_writer_as_pooled_returns_it_to_pool` (workaround) | passes |

## Cause

When it switches to a reader, the plugin returns the writer connection to the pool only if it flagged that connection as pooled ([`switchToReader`](https://github.com/aws/aws-advanced-jdbc-wrapper/blob/4.7.0/wrapper/src/main/java/software/amazon/jdbc/plugin/readwritesplitting/UnifiedReadWriteSplittingPlugin.java#L759-L761)):

```java
if (this.isWriterConnFromInternalPool) {
  this.closeWriterConnectionIfIdle();
}
```

The flag is set for writer connections the plugin opens itself ([here](https://github.com/aws/aws-advanced-jdbc-wrapper/blob/4.7.0/wrapper/src/main/java/software/amazon/jdbc/plugin/readwritesplitting/UnifiedReadWriteSplittingPlugin.java#L704-L705) and [here](https://github.com/aws/aws-advanced-jdbc-wrapper/blob/4.7.0/wrapper/src/main/java/software/amazon/jdbc/plugin/readwritesplitting/resolver/TopologyReaderResolver.java#L68-L69)), and reader connections are flagged the same way ([here](https://github.com/aws/aws-advanced-jdbc-wrapper/blob/4.7.0/wrapper/src/main/java/software/amazon/jdbc/plugin/readwritesplitting/resolver/EndpointReaderResolver.java#L101)). The initial connection is different: it is adopted as the writer in [`updateInternalConnectionInfo`](https://github.com/aws/aws-advanced-jdbc-wrapper/blob/4.7.0/wrapper/src/main/java/software/amazon/jdbc/plugin/readwritesplitting/UnifiedReadWriteSplittingPlugin.java#L793-L803) through `bindWriter`, without `markWriterFromPool`. The flag stays `false` even though that connection also came from the internal pool.

A likely fix is to set the flag when adopting the current connection as the writer:

```java
if (this.helpers.connectionUpdatePolicy.shouldUpdateWriter(this, currentConnection, currentHost)) {
  this.markWriterFromPool(Boolean.TRUE.equals(this.pluginService.isPooledConnection()));
  this.bindWriter(currentConnection, currentHost);
}
```

## Workaround

Right after opening a connection, mark its writer connection as pooled:

```java
if (connection.isWrapperFor(UnifiedReadWriteSplittingPlugin.class)
    && Boolean.TRUE.equals(connection.unwrap(PluginService.class).isPooledConnection())) {
  connection.unwrap(UnifiedReadWriteSplittingPlugin.class).markWriterFromPool(true);
}
```

Switching back to the writer later takes a writer connection from the pool again, as it does for any writer connection the plugin opened itself.
