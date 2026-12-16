# Changelog

All notable changes to this project are documented in this file. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses semantic versioning.

## [0.2.0] - 2026-12-16

### Security

- External-table transfers are gated on the SQL statement the client actually
  sent. A server-requested `l` (load), `u`/`U` (unload), or `e` (log/bad/stats)
  message is accepted only for a fully parseable statement naming `EXTERNAL`
  with `REMOTESOURCE`, and only when the server-named path matches a literal
  path extracted from that statement (`CREATE EXTERNAL TABLE '...'`,
  `FROM EXTERNAL '...'`, `DATAOBJECT('...')`). The generated `NZ_BULK_...`
  marker is the only load path accepted for in-memory bulk prepared batches.
  Refusals raise `SQLException` with SQLState `08006` and fault the connection
  so it cannot be reused; reconnect is required.
- Ordinary external-table files now require `localDataDir` and the resolved
  path must stay inside it. Unload/load targets and ancestor directories below
  the root are checked for symbolic links/reparse points. Windows device paths
  (`\\.\`, `\\?\`, `//./`, `//?/`) are refused except a simple Windows named
  pipe (`\\.\pipe\NAME`). Log files are always written inside `localDataDir`,
  never at the server-supplied directory. A declared `LOGDIR` must match the
  server directory, the log name must be a simple file name, the log type must
  be `1`/`2`/`3` (`.nzlog`/`.nzbad`/`.nzstats`), and existing logs are preserved
  with a `.2`/`.3` suffix. Bulk loads drain server log payloads without creating
  files.
- Added offline security coverage (statement analyzer, path/confinement and
  log validation, in-memory bulk marker handling, and a TCP fake-server suite
  proving refusal during open and ordinary queries plus connection faulting)
  and live nested native path coverage on Windows and Linux.

### Added

- `localDataDir` and `externalTableTransfers` connection options, exposed on
  `NetezzaDataSource` as `setLocalDataDir`/`setExternalTableTransfers`.
  `externalTableTransfers` defaults to `true`; setting it to `false` refuses
  every server-requested external-table transfer and also disables the bulk
  prepared-batch external path, forcing row-by-row inserts.
- `sslTargetHost` connection property (and `NetezzaDataSource.setSslTargetHost`):
  the host name presented for TLS SNI and matched against the server
  certificate instead of the dialed host, so `sslmode=verify-full` works
  through a loopback SSH tunnel or another forwarder whose address the
  certificate does not name. Dialing still uses the URL host; unset, the
  dialed host is used as before. Mirrors the .NET (1.14.0), Rust and Node
  drivers' `SslTargetHost`/`sslTargetHost`.

### Changed

- **Breaking:** applications using raw external-table SQL must configure
  `localDataDir` and name the file path as a literal in the statement. A
  statement that references an external source only by a bare name authorizes
  no path and fails closed. In-memory bulk prepared batches keep working
  without `localDataDir`. Set `externalTableTransfers=false` when the
  application does not use external tables.

### Fixed

- TLS sessions could never complete for `require`/`verify-ca`/`verify-full`:
  the server's `'N'` confirmation after a successful upgrade was treated as
  a refusal. The refusal error now applies only when no TLS session was
  established, matching the other drivers' negotiation loop. Found while
  verifying `sslTargetHost` against a live appliance through an SSH tunnel.

### Documented

- `TIMETZ` binary decoding already renders the correct offset sign and `+00`
  for a stored zero zone (Netezza normalises `-00` to `+00`). A comment now
  records why the zone must be negated.

## [0.1.0]

### Added

- Pure Java JDBC 4.3 driver for IBM Netezza Performance Server, Java 17+, no runtime dependencies.
- Streaming forward-only/read-only result sets with lazy DBOS decoding.
- Prepared and callable statements, JDBC escapes, `java.time` getters and `getObject(..., Class)`.
- JDBC 4.3 `DatabaseMetaData` backed by Netezza catalog views.
- Plain, MD5 and SHA-256 password authentication; TLS with `sslmode`, custom CAs, trust stores and mutual TLS.
- External-table import/export over `REMOTESOURCE 'jdbc'`, including compressed internal format and log capture.
- Automatic bulk path for multi-row `INSERT ... VALUES` batches with row-by-row fallback.
- Server notices exposed as `SQLWarning` chains and through an optional listener.
- Query timeouts and cancellation with SQLState `57014` and session recovery.
- `NetezzaDataSource` and the `org.netezza.Driver` compatibility alias.
- Offline (127), LIVE (181) and shared conformance (108/108, 216/216 Java + C#) test suites.
- Release build metadata: sources and javadoc jars, GitHub Packages deployment, GitHub Release workflow and reproducible archives.
- `CHANGELOG.md`, `SECURITY.md` and `CONTRIBUTING.md`.

### Changed

- The conformance runner moved from the published jar to the test sources.
- The jar declares `Automatic-Module-Name: com.justybase.netezza`.

### Known limitations

- Parameters are rendered as SQL literals on the client; there is no server-side bind support.
- No named `CallableStatement` parameters, savepoints, scrollable/updatable result sets, Kerberos/GSSAPI or built-in pooling.
- `Driver.jdbcCompliant()` reports `false`.
