# XD-1293 indexing limitations

## IDX-001: Support `requiresIndex` for migration scripts

Status: **open and deferred**.

### Current behavior

Migration scripts may scan when no suitable lookup index is available.
For example, the final unique index may need to wait until a script removes duplicate keys.
Plan for slower lookups when a script must scan.
A scan does not relax uniqueness, installed constraints, or readiness checks.
Migration scripts do not support `requiresIndex`.

### Future requirement

Use a suitable existing index for a lookup marked `requiresIndex`.
If none exists, create a suitable temporary index before the script runs.
Verify that the temporary index supports the required keys and covers the records the lookup needs.
A scan does not satisfy `requiresIndex`.
Clean up the temporary index without disturbing retained indexes or required index builds.
