# XD-1293 schema migration limitations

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

## SCH-001: Change the parents of an existing class

Status: **approved scope limit**. Put the read-only check in place and verify
it before release. This document does not establish that the check is enforced.

Before any migration writes, run a read-only check if the migration adds,
removes, or replaces parents of an existing class. Check the class and all its
descendants for rows. Reject the change if any of them contains rows or if the
check cannot prove the whole hierarchy is empty. The error must name the class
and the requested parent change. It must say whether the check found rows or
could not prove emptiness.

Unchanged hierarchies remain supported, even when they contain rows. New empty
subclasses and parent changes in proven empty hierarchies remain supported.
Normal migration checks still apply.

For supported cases, prove physical index coverage after the last relevant
change. Enumerate stored rows without using any index. Compare those rows
with direct index hits.
Schema and collection metadata alone do not prove coverage. Verify coverage
before any affected operation relies on indexed reads or uniqueness, including
migration scripts, and before startup reports readiness. All other coverage
checks still apply.

In a YouTrackDB test, direct lookups in an existing parent index missed old
rows after a populated child was attached. With duplicate keys, a rebuild
failed. After the database reopened, the index was still registered but
physically empty.
Rebuilding is not a supported workaround for these excluded changes.

Track follow-up verification of automatic index maintenance across inheritance
changes separately from transactional index support.
