# Security policy

## Supported versions

| Version | Supported |
|---|---|
| 0.2.x | Yes |
| < 0.2 | No |

Security fixes are released as a new patch or minor version. Published GitHub Releases are immutable;
a fixed release gets a new version number.

## Reporting a vulnerability

Please **do not** open a public issue for a security problem. Use GitHub's private vulnerability reporting
for this repository: [Report a vulnerability](https://github.com/justybase/justybase.nz.java/security/advisories/new).
Include the driver version, JDK version, Netezza release, a minimal reproduction and the impact you observed.
You should receive an acknowledgement within a few working days. If the report is accepted, a fix and an
advisory are prepared together before the details are made public.

## Security notes for users

- Supply credentials through `Properties`, never in URLs, logs or source control.
- Use `sslmode=verify-full` when the server certificate and hostname must be verified; custom CAs,
  trust stores and mutual TLS are supported through the documented connection options.
- Netezza does not expose server-side bind parameters. This driver renders `PreparedStatement` values as
  quoted SQL literals on the client: **both the SQL template and the parameter values must be trusted**.
  Validate untrusted input before passing it as a parameter.
- `maxStreamBytes` bounds stream materialization (16 MiB by default); lower it for untrusted streams.
- External-table transfers are authorized only by the SQL statement the client actually sent: it must name
  `EXTERNAL` with `REMOTESOURCE` and the server-named path must match a path literal from that statement (or
  the generated `NZ_BULK_...` marker for in-memory bulk batches). Ordinary load/unload/log files require
  `localDataDir` confinement. Device paths are refused except a simple Windows named pipe
  (`\\.\pipe\NAME`); logs are always written inside `localDataDir` under a validated name and type, never
  at the server-supplied directory. A refused transfer raises `SQLException` (`08006`) and faults the
  connection; reconnect instead of reusing it. `externalTableTransfers=false` refuses every transfer and
  disables the bulk external path.
- Residual risk: path checks are path-based rather than handle-based, so a local attacker able to swap
  entries inside a writable `localDataDir` between validation and open (symlink TOCTOU) is outside this
  model. Keep `localDataDir` private to the application account.
