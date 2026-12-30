# DNQ disk migration demo

Build the launcher from the repository root with Java 21:

```sh
./gradlew :dnq-migration-demo:installDist
demo=dnq-migration-demo/build/install/dnq-migration-demo/bin/dnq-migration-demo
base=$(mktemp -d)
"$demo" v1 "$base"
"$demo" v2 "$base"
"$demo" repeat "$base"
```

Use the same dedicated local directory for all three commands. No other tool or service may access that database while the demo runs. The bundled credentials are for this local demo only. To start over, use a new directory; the launcher never deletes a database.

1. `v1` creates the `people` database, initializes empty migration history, and seeds two people with `firstName` and `lastName`.
2. `v2` reopens it with the V2 Kotlin model. DNQ prepares `displayName`, runs `populate-person-display-name`, enforces that the field is required and commits completion. The launcher checks the stored values, schema and history in a fresh read.
3. `repeat` reopens with the same model and script ID. The script body fails if called in this mode, so a successful run with `script executions=0` proves it did not replay.

`v1` refuses an existing target. `v2` and `repeat` refuse missing, unrelated or incomplete demo data before migration.

For a single launch command on first and subsequent starts, pass `mode = DiskStartupMode.CREATE_OR_MIGRATE`
to `withMigratedDiskStore`. DNQ builds a new database at the current model and records all supplied
script IDs without running them. An existing database must have initialized DNQ history; it follows
`MIGRATE_EXISTING`, including obsolete schema cleanup. Missing history never means a fresh database.
Use `MIGRATE_EXISTING` instead when a missing database should stop deployment.

Both launchers follow `dnq.autoIndexSimpleProperties` (default `true`). The demo passes
`autoIndexSimpleProperties = false` to isolate the indexes its models request explicitly.
Keep the same setting across starts unless changing automatic index coverage is intentional.

A declared link uses its declaring type in the edge name. For example, `Issue.reviewer` uses
`Issue__reviewer_link` and `out_Issue__reviewer_link`; a subtype inheriting the link uses the
same edge class. Migration descriptors resolve by declaring owner and stored name, not merely
by a name shared with another type. Distinct owners can reuse a link name, but a conflicting
target, width or relationship kind for the same stored end is rejected. Recreate development
stores created before this naming change; startup does not guess how to split earlier
unqualified edges.

## Recover from a failed startup

`withMigratedDiskStore` logs recovery guidance by default. To report it through your own
deployment tooling, supply `onStartupFailure = { recovery, cause -> ... }` and use
`recovery.guidance`. The launcher still throws the original exception. The callback runs
under exclusive custody after target admission, not for errors in the service block.
Do not attempt to open the store from inside the callback.

- `MIGRATION_ROLLED_BACK` means the script and history transaction rolled back. Correct the
  failure and retry. Prepared classes and reserved IDs may remain.
- `COMMIT_UNCERTAIN` means DNQ cannot confirm the transaction outcome. Reopen with the same
  release and catalog. Let stored history decide which scripts are pending.
- `CLEANUP_PENDING` and `INDEXES_UNCONFIRMED` mean the migration committed. Retry with
  `MIGRATE_EXISTING` and the same model, index settings and cleanup policy. Do not replay scripts.
- `INDEX_REPAIR_REQUIRED` means startup cannot proceed with the current indexes or authority.
  Check the reported conflict. For a known duplicate, supply a new corrective script as in
  the scheduled-index example. Never clear a pending build marker by hand.
- `RUNTIME_INITIALIZATION_FAILED` means the schema is ready. Fix initialization and reopen.
- `PREPARATION_FAILED` requires checking the target, model and history before proceeding.
  `FRESH_INCOMPLETE` means creation did not reach a committed baseline. Do not adopt a partial
  database as new; initialize an absent target.

## Register migrations

`setString` and the other typed setters write native scalar values, even for properties with
Kotlin validators such as `length`, `min`, `email` or `requireIf`. Scripts do not run those
validators. Ensure the final data satisfies application rules before the batch completes.
Native storage constraints and final required-field checks still apply.

Scripts address stored names and exact native values: `String`, `Boolean`, `Byte`, `Short`,
`Int`, `Long`, `Float`, and `Double`. Use `Long` epoch milliseconds for `DateTime`.
`query(type)` scans stored records (polymorphically by default); each `MigrationRecord`
exposes `localId`, `has`, typed nullable and non-null getters, and typed setters.
`get(name, type)`, `getNotNull(name, type)` and `set(name, type, value)` cover the same
scalar types. A missing value reads as `null`, not a Kotlin delegate default; `has` tests
presence. Writing `null` clears a compatible, unprotected field, including a retired
field. Numeric coercion and TEXT/BLOB content writes are not part of this API.
`getString` reads an ordinary string, not a TEXT payload.

Set-valued properties use the same eight element types. `getStringSet("tags")` returns a
detached snapshot, empty if absent. `setStringSet("tags", setOf("bug", "urgent"))`
replaces the set. `addString("tags", "reviewed")` and `removeString("tags", "urgent")`
return whether membership changed. Removing the last member, assigning `null` or assigning
an empty set clears the stored value. For generic code use `getSet`, `setSet`, `addToSet`
and `removeFromSet` with the element class. Use the same calls for intermediate sets.

Pass named Kotlin objects directly to `withMigratedDiskStore` using `scripts = listOf(...)`.
This example uses the same history ID as the display-name demo:

```kotlin
object PopulateDisplayName : Migration {
    override val id = "populate-person-display-name"

    override fun MigrationContext.migrate() {
        for (person in query("Person")) {
            val first = person.getStringNotNull("firstName")
            val last = person.getStringNotNull("lastName")
            person.setString("displayName", "$first $last")
        }
    }
}
```

Without an explicit `id`, DNQ uses the object's simple name. Preserve the old ID when renaming
a shipped migration or replacing a lambda. Only IDs are stored, not ordinals. Lower `ordinal`
values run first; equal values keep list order. Both objects and `MigrationScript` lambdas
default to `1000`. Keep mutable execution state out of singleton objects.

## Provide enum constants and singletons before runtime initialization

A direct upgrade can skip the release that normally creates a constant or settings record.
Use the stored type and constant names. The block runs only if the record is missing.

```kotlin
val backfill = MigrationScript("backfill-issue-phase") {
    val ready = ensureEnum("Phase", "READY") { setString("title", "Ready") }
    val settings = ensureSingleton("Settings") { setBoolean("enabled", true) }
    val phase = link("Issue", "phase", "Phase")
    if (settings.getBoolean("enabled") == true) {
        for (issue in query("Issue")) if (issue.getLink(phase) == null) issue.setLink(phase, ready)
    }
}
```

Resolve each record once outside large loops. Lookup scans the type and its descendants and
rejects multiple matches. Supply required data before the pending script batch commits.
A failed creation block aborts the batch even if the script catches the exception.

Normal enum initialization still refreshes current constants. For native DNQ singletons,
DNQ runs the existing `initSingleton()` after a script creates the record, retrying on the
next startup if initialization rolled back. Write initializers to preserve script-provided
values where needed. A singleton implemented as an ordinary application type gets no DNQ
callback. The application must supply its defaults or track its own pending initialization.

## Create records in a script

`create(type)` takes a stored class name. It returns a record immediately. Later scripts see it
through `query(type)` and can link it to other records before commit. A scan already in progress
does not revisit its own inserts.

```kotlin
val extract = MigrationScript("extract-contacts") {
    for (person in query("Person")) {
        create("Contact").setString("address", person.getStringNotNull("email"))
    }
}
val promote = MigrationScript("promote-contacts") {
    for (contact in query("Contact")) {
        create("Customer").setString("email", contact.getStringNotNull("address"))
        contact.delete()
    }
}
```

If V2 models `Contact`, run `extract` there. V3 models `Customer` instead and supplies both
scripts. On a stepped upgrade V3 skips `extract`; `promote` must empty the obsolete class
unless data purge is enabled. On a direct V1 → V3 upgrade, `Contact` is absent from both
storage and the target model. It is temporary for this script batch. Reading an absent type
does not create it.

Temporary records use per-class local IDs that must not escape the batch. DNQ removes them
before commit even with data purge off. Disconnect temporary records from surviving permanent
records in **both** directions first, or the batch fails. Existing classes are never made
temporary. Permanent records use the ordinary local ID sequence; aborted attempts can leave gaps.

### Run the contact directory upgrade

The `contact-leap` application keeps member tags and biographies while replacing a legacy
email field with validated, indexed customer records. V2 stores a contact for each member.
V3 creates customers, links each one to its member, and removes the contacts. The same
V2 script creates only temporary contacts when the application skips directly to V3.

```sh
direct=$(mktemp -d)
stepped=$(mktemp -d)
"$demo" contact-leap v1 "$direct"
"$demo" contact-leap v1 "$stepped"
"$demo" contact-leap v2 "$stepped"
for store in "$direct" "$stepped"; do
    "$demo" contact-leap fail "$store"
    "$demo" contact-leap v3 "$store"
    "$demo" contact-leap repeat "$store"
done
"$demo" contact-leap compare "$direct" "$stepped"
```

`fail` aborts after the customer and relationship writes. The stepped route retains its V2
contacts and completion ID, while the direct route retains neither. `repeat` checks ordinary
DNQ reads without executing scripts. `compare` compares logical results, not native record IDs.

## Reciprocal Issue → Project move

Use a fresh dedicated directory. This scenario uses an optional `Issue.project` link and the reciprocal `Project.issues` collection; it does not change the relationship declarations.

```sh
links=$(mktemp -d)
"$demo" issue-project v1 "$links"
"$demo" issue-project v2 "$links"
"$demo" issue-project repeat "$links"
```

V1 seeds two projects and three issues. `v2` moves one issue to the other project, then a second script reads the new assignment in the same transaction. The application reads both relationship ends after startup and checks that the other issues stayed in place. `repeat` supplies the same two script IDs and verifies zero executions.

To demonstrate rollback, insert `"$demo" issue-project fail "$links"` between `v1` and `v2`. The second script deliberately throws after reading the successful move. The command succeeds only if startup refuses, a fresh open still finds the original relationships, and neither script is recorded as complete. Then run `v2` normally.

## One-way Issue → Reviewer assignment

Use a fresh dedicated directory. `Issue.reviewer` is optional, and `Reviewer` declares no reverse link.

```sh
reviews=$(mktemp -d)
"$demo" reviewer v1 "$reviews"
"$demo" reviewer v2 "$reviews"
"$demo" reviewer repeat "$reviews"
```

`v2` reassigns `ISSUE-42` from Kai to Sam and a later migration script reads the new assignment. The launcher checks the unchanged assignments and an issue that intentionally has no reviewer. `repeat` verifies that neither script runs again.

## Independent reviewer and project links

Use a fresh directory. Both versions declare `Issue.reviewer` and `Issue.project` as independent optional directed links. The scripts use ordinary stored-name link descriptors.

```sh
links=$(mktemp -d)
"$demo" independent-links v1 "$links"
"$demo" independent-links fail "$links"
"$demo" independent-links v2 "$links"
"$demo" independent-links repeat "$links"
```

The failed launch observes the reviewer move and then rolls it back. V2 moves `ISSUE-42` from Kai to Sam and leaves all project assignments untouched, including unassigned issues. The launcher checks both relationships through ordinary DNQ reads. On restart neither script runs again.

## Edit both installed links from stored-name script descriptors

Use a fresh directory. Both links already exist; there is no schema change and no catalog grant. V2 uses two ordinary scripts with stored-name descriptors to move `ISSUE-42` from Kai/Core to Sam/Web. A later script sees both changes before commit.

```sh
moves=$(mktemp -d)
"$demo" two-local-moves v1 "$moves"
"$demo" two-local-moves fail "$moves"
"$demo" two-local-moves v2 "$moves"
"$demo" two-local-moves repeat "$moves"
```

Abort restores both old assignments. The scripts check both assignments before committing them with their completion IDs. Restart reruns neither move.

## Combine existing and new relationships in one upgrade

V1 has a reviewer and watchers but no project link. A single V2 script reassigns the reviewer, creates and assigns the project link, then adds and removes watchers. A V3 script reads all three relationships and writes a required summary. Neither script declares its relationships in advance.

```sh
direct=$(mktemp -d)
stepped=$(mktemp -d)
"$demo" mixed-links v1 "$direct"
"$demo" mixed-links v1 "$stepped"
"$demo" mixed-links v2 "$stepped"
for store in "$direct" "$stepped"; do
    "$demo" mixed-links fail "$store"
    "$demo" mixed-links v3 "$store"
    "$demo" mixed-links repeat "$store"
done
"$demo" mixed-links compare "$direct" "$stepped"
```

The failed direct upgrade restores the original reviewer and watchers, removes the uncommitted project layout and leaves both scripts pending. The failed stepped upgrade preserves V2 and retries only the summary. Both routes finish with `Sam / Core / Ada, Cam` for `ISSUE-42`. The other issue keeps its original assignments. Repeat launches execute neither script.

## Add an optional project link to existing issues

Use a fresh directory. V1 contains Issues with `projectCode` and Projects with `code`, but no relationship. V2 installs optional `Issue.project` and links the existing rows by exact code.

```sh
backfill=$(mktemp -d)
"$demo" project-backfill v1 "$backfill"
"$demo" project-backfill fail "$backfill"
"$demo" project-backfill v2 "$backfill"
"$demo" project-backfill repeat "$backfill"
```

The failed launch rolls back the new relationship layout and assignments together. Retry links two issues to `core` and one to `web`, and leaves the unknown code unassigned. It refuses to guess if an issue's code matches more than one project. All original rows keep their identities and neither script runs on restart.

## Add a project link from a stored-name script descriptor

V1 has Issues and Projects but no relationship. V2 declares optional `Issue.project`. Its script calls `setLink` with
`link("Issue", "project", "Project")`; it does not declare a grant or link
preparation in the script catalog. The first call creates the exact layout in
the script transaction.

```sh
first_use=$(mktemp -d)
"$demo" project-first-use v1 "$first_use"
"$demo" project-first-use fail "$first_use"
"$demo" project-first-use v2 "$first_use"
"$demo" project-first-use repeat "$first_use"
```

Abort removes both the new layout and its assignments. On retry a later script sees the pending assignments, and ordinary DNQ reads them after commit. Restart does not rerun either script.

## Make the backfilled project link required

Continue with the completed optional backfill directory above. The first V3 launch fails because `ISSUE-00` is unassigned. `resolve` uses the ordinary optional V2 delegate to assign it to `web`. Then V3 can enforce exactly one project per issue without rerunning the backfill.

```sh
"$demo" project-backfill v3 "$backfill"  # expected to fail until the missing assignment is resolved
"$demo" project-backfill resolve "$backfill"
"$demo" project-backfill v3 "$backfill"
"$demo" project-backfill required-repeat "$backfill"
```

The demo launcher checks its input before asking DNQ to tighten the constraint. Migration authors are responsible for backfilling existing rows: DNQ does not scan untouched issues for missing assignments. Reopening V3 reads all projects through the required delegate.

## Skip V2: go directly to a required project link

Both stores begin at V1 with no project link and a matching project code for every issue. The direct V3 launch backfills the link and makes it required in the same writer transaction. The stepped route commits V2's optional backfill first, then tightens it in V3.

```sh
direct=$(mktemp -d)
stepped=$(mktemp -d)
"$demo" required-project-leap v1 "$direct"
"$demo" required-project-leap v1 "$stepped"
"$demo" required-project-leap fail "$direct"
"$demo" required-project-leap v2 "$stepped"
"$demo" required-project-leap v3 "$direct"
"$demo" required-project-leap v3 "$stepped"
"$demo" required-project-leap repeat "$direct"
"$demo" required-project-leap repeat "$stepped"
"$demo" required-project-leap compare "$direct" "$stepped"
```

Both routes use the same ordinary `setLink` script. The V3 model requires the project; the descriptor describes only its single-link width, not the model minimum. The observer script checks all assignments, then DNQ checks required links on affected records before committing. The failed direct attempt leaves no project layout, assignments or completed scripts. Both success routes preserve row identities. Restart runs neither script.

## Many-to-many watcher membership changes

Use a fresh dedicated directory. Both `Issue.watchers` and `Watcher.watchedIssues` are collections.

```sh
memberships=$(mktemp -d)
"$demo" watchers v1 "$memberships"
"$demo" watchers v2 "$memberships"
"$demo" watchers repeat "$memberships"
```

`v2` removes Ada from `ISSUE-42`. Bea still watches `ISSUE-42`, and Ada still watches `ISSUE-99` alongside Cam. A second script and the application verify both named ends and the retained memberships. `repeat` verifies that neither script runs again.

Continue the same database to V3 to add Cam to `ISSUE-42` without removing Cam's existing watch on `ISSUE-99`:

```sh
"$demo" watchers fail "$memberships"
"$demo" watchers v3 "$memberships"
"$demo" watchers repeat "$memberships"
```

The optional `fail` launch rolls back the V3 addition and verifies V2's committed removal stays intact. The V3 scripts verify the added membership from both ends.

## One-way watcher collection: addition and removal

Here `Issue.watchers` is a directed collection: a watcher does not declare a reverse link. Use a fresh directory, and run V2 before V3; each changes one membership in its own committed migration.

```sh
subscriptions=$(mktemp -d)
"$demo" directed-watchers v1 "$subscriptions"
"$demo" directed-watchers v2 "$subscriptions"
"$demo" directed-watchers fail "$subscriptions"
"$demo" directed-watchers v3 "$subscriptions"
"$demo" directed-watchers repeat "$subscriptions"
```

V2 adds Cam to `ISSUE-42`. The optional `fail` launch removes Ada, lets a later script see the removal, and deliberately aborts. The launcher checks that V2's membership and script history survived. V3 then removes Ada successfully while preserving the other watchers. The repeat launch proves zero executions.

## One-to-one approval reassignment

Use a fresh directory. Both `Issue.approver` and `Approver.issue` are optional single links.

Declare the two stored ends together so that the script keeps its one-to-one
semantics even if a later application drops the inverse. Assigning a new
approver also clears their previous issue. Do not write the reverse end separately.

```kotlin
val approval = link("Issue", "approver") opposite link("Approver", "issue")
val (approver, approvedIssue) = approval
issue.setLink(approver, bob)
check(bob.getLink(approvedIssue)?.localId == issue.localId)
```

`approval.left` and `approval.right` are the same handles returned by
destructuring. Creating the definition does not access storage. Historical
ends are resolved by stored owner, name, target, width and relationship kind;
incompatible definitions are rejected.

```sh
approvals=$(mktemp -d)
"$demo" approval v1 "$approvals"
"$demo" approval fail "$approvals"
"$demo" approval v2 "$approvals"
"$demo" approval repeat "$approvals"
```

V2 gives `ISSUE-42` to Bea, who already approves `ISSUE-99`. Ada loses her old assignment to `ISSUE-42`, `ISSUE-99` becomes unassigned, and Cam's approval is untouched. The optional `fail` launch verifies that the two original pairs are restored before retry.

## Existing required owner reassignment

Use a fresh directory. The one-way `Issue.owner` link is required in both versions.

```sh
owners=$(mktemp -d)
"$demo" required-owner v1 "$owners"
"$demo" required-owner v2 "$owners"
"$demo" required-owner repeat "$owners"
```

V2 reassigns `ISSUE-42` from Kai to Sam and the next script reads the new owner. The launcher checks the installed one-owner constraint and verifies that the other issues retained their owners. No requirement is added or weakened.

## Parent–child document move

Use a fresh directory. `Folder.documents` is an optional child collection and `Document.folder` is a required parent.

```kotlin
val (folder, documents) = parent("Document", "folder") opposite children("Folder", "documents")
document.setLink(folder, published)
```

The child-to-parent end comes first. Use `parent` for `xdParent` and for each
alternative `xdMultiParent` role; use `child` for a single inverse or `children`
for a collection. These descriptors specify width, not a minimum. Moving a
child disconnects its previous owner. Assigning
an occupied single-child slot detaches the displaced child without deleting it.
A later script in the same batch can reassign or explicitly delete that child.
When the batch finishes, each affected surviving child must satisfy the final
model's parent minimum across its roles, and each required child end must be
populated. An unrelated record not touched by the migration is not backfilled
merely because its model gained a minimum.

```sh
folders=$(mktemp -d)
"$demo" folder v1 "$folders"
"$demo" folder fail "$folders"
"$demo" folder v2 "$folders"
"$demo" folder repeat "$folders"
```

V2 moves the Guide from Drafts to Published. The other documents keep their parents. The demo checks both named directions and the stored parent-role fields. The optional `fail` launch proves the original ownership is restored before a retry.

## Skip V2: direct versus stepped scalar upgrade

V2 adds and populates an optional `normalizedName`. V3's Kotlin model no longer declares that field, but its script needs it to populate required `displayName`. The producer uses `setString("normalizedName", value)` and the consumer uses `getStringNotNull("normalizedName")`, with no intermediate registration. Direct V1 → V3 writes a native raw string without adding a field declaration. On a stepped upgrade V2's declaration may remain under `OPEN_EXISTING`. Both routes retain the stored values and allow the V3 public read.

`SkippedScalarDemo.kt` passes a mixed list to the launcher. It lists the V3 lambda first, but the V2 `NormalizeName` migration has ordinal `900`, so it runs before the lambda (default `1000`). The explicit V2 ID preserves the completion history of the original lambda.

```sh
direct=$(mktemp -d)
stepped=$(mktemp -d)
"$demo" leap v1 "$direct"
"$demo" leap v1 "$stepped"
"$demo" leap v2 "$stepped"
"$demo" leap fail "$direct"
"$demo" leap fail "$stepped"
"$demo" leap v3 "$direct"
"$demo" leap v3 "$stepped"
"$demo" leap repeat "$direct"
"$demo" leap repeat "$stepped"
"$demo" leap compare "$direct" "$stepped"
```

`fail` deliberately aborts the V3 script after it changes data. The direct path keeps both scripts pending; the stepped path preserves the already committed V2 data and completion. On retry the direct path runs both scripts, while the stepped path runs only V3. Each launch checks that the original row identities are retained. `compare` checks the same persisted values, constraints, and completed IDs across the two stores.

## Omit a relationship without a migration script

V1 assigns reviewers. This alternative V3 simply removes the reviewer delegate. It supplies **no migration scripts** and does not copy or erase any data. Run `omit` twice to check that both the upgrade and an ordinary restart preserve the stored assignments.

```sh
omitted=$(mktemp -d)
"$demo" reviewer-leap v1 "$omitted"
"$demo" reviewer-leap omit "$omitted"
"$demo" reviewer-leap omit "$omitted"
```

## Skip V2: read a historical reviewer link

V2 moves `ISSUE-42` from Kai to Sam. V3 no longer declares `Issue.reviewer`, but its migration reads the retained link to populate required `Issue.reviewerName`. Both scripts use the ordinary stored-name descriptor `link("Issue", "reviewer", "Reviewer")`, without any catalog grant. The old relationship remains on disk even when neither script runs.

```sh
direct=$(mktemp -d)
stepped=$(mktemp -d)
"$demo" reviewer-leap v1 "$direct"
"$demo" reviewer-leap v1 "$stepped"
"$demo" reviewer-leap v2 "$stepped"
"$demo" reviewer-leap fail "$direct"
"$demo" reviewer-leap fail "$stepped"
"$demo" reviewer-leap v3 "$direct"
"$demo" reviewer-leap v3 "$stepped"
"$demo" reviewer-leap repeat "$direct"
"$demo" reviewer-leap repeat "$stepped"
"$demo" reviewer-leap compare "$direct" "$stepped"
```

The failed direct attempt leaves Kai assigned and both scripts pending. The failed stepped attempt keeps V2's committed reassignment to Sam. Retrying both paths produces the same reviewer names, retained links and completed IDs; restarting runs neither script.

## Skip V2: combine a historical link and scalar

Run the same direct/stepped commands as above with two fresh directories and `routing-leap` in place of `reviewer-leap`.

V2 moves `ISSUE-42` to Sam and writes optional `normalizedQueue` for every issue using ordinary `setString`. V3 declares neither input, but reads both with ordinary `getLink` and `getStringNotNull` to populate required `routingLabel` (for example, `urgent / Sam`). Direct V1 → V3 stores the normalized strings without declaring the field; V2's declaration can remain on `OPEN_EXISTING` in the stepped route. After a failed V3 attempt, the direct store retains neither V2 data change; the stepped store retains both. Retry brings the stores to the same final values. Both historical inputs remain readable and restart does not rerun scripts.

## Schedule constraints and recover a partially built set of indexes

Use `MIGRATE_EXISTING` to add new model classes, including empty subclasses of populated types. DNQ creates parents before their children and assigns identities before running scripts. A script failure can leave prepared, empty classes in place; retry reuses their identities. You can also attach, detach or change the parent of an existing class if the entire old subtree is modeled and empty. `OPEN_EXISTING` refuses class additions and parent changes.

Both modes install new optional and required relationships, even with no pending scripts. Ordinary reciprocal ends can switch between optional and required without changing their maximum cardinality. A relationship may point to its own type; a reciprocal pair needs two distinct stored names. Partial or incompatible storage still blocks startup. Making a relationship required does not assign existing rows: provide a backfill if they need values. Use `MIGRATE_EXISTING` when the change also adds an entity class or an application index.

Modeled links use the declaring type and stored name for their physical edge classes: `Issue.project` is `Issue__project_link`, with `out_Issue__project_link` on Issue. An inherited link keeps its declaring type's name; an explicitly overridden link gets its own. Logical link names in migration descriptors and DNQ queries remain `project`. Native index names include these physical BAG names, for example `Issue_out_Issue__project_link_scope_unique` for `(scope, project BY VALUE)`.

Removing one end of a pair leaves its old edges on disk. A directed write no longer maintains that inverse. To keep the pair restorable, use a bidirectional descriptor for changes in intermediate scripts. When reactivating a pair, DNQ checks the two existing edge classes for matching assignments **before** running scripts. If the check fails, reconcile the assignments in a release that still uses the directed model. Unchanged pairs do not trigger this scan.

`MIGRATE_EXISTING` creates missing scalar fields and drops obsolete application indexes inside the script transaction. A script failure rolls back those field additions, index drops and data changes together. Class preparation, sequence reservations and restoration of retired BAG declarations can already have committed. `OPEN_EXISTING` can run transactional migrations but refuses missing or obsolete application indexes.

New application indexes are built outside a transaction after the script batch commits. DNQ records the missing names with the scripts and checks the resulting definitions in one final transaction. A confirmed duplicate-key failure preserves earlier successful indexes; repair the data and retry.

After an interruption, resume with `MIGRATE_EXISTING` or `CREATE_OR_MIGRATE` on the same release.
Even a registered index can be empty or partially populated. DNQ checks the entire recorded batch
against the application model and ownership policy before dropping any unconfirmed registrations.
It rebuilds missing indexes and confirms the batch without replaying completed scripts. If a
definition no longer matches or an index is protected, startup stops rather than guessing what
to drop. `OPEN_EXISTING` does not authorize index recovery.

### Retire schema or purge obsolete data

By default, `MIGRATE_EXISTING` removes unused scalar, set, TEXT/BLOB and relationship BAG declarations after scripts commit. Stored values, payloads and edges survive. Empty obsolete entity and edge classes are dropped. A populated obsolete entity class blocks migration unless scripts empty it or you explicitly request a purge.

Use the ordinary typed setter, for example `row.setString("oldCode", null)`, to clear
a compatible unprotected retired field. `row.delete()` can
also delete an individual record of a current or retired application type during migration.
It removes incident edges without cascading to neighboring entities. Reconnect surviving
peers that lost required links before the batch ends. Protected client data blocks explicit
deletion. If deleted records contained payloads, DNQ checks for surviving references before
removing the payloads. This can require a scan even when automatic purge is off.

A Kotlin override using the same stored link name reuses the inherited edge, including
its BY VALUE backing. Keep the same target type, cardinality, relationship kind, opposite
end and deletion policies. Give a genuinely different relationship a distinct stored name.

A fully described historical link can still read or edit retired edges without BAG declarations. An absent optional link reads as empty, and a first assignment can create the typed edge storage. This also applies when skipping the release that introduced the link. Check the owner, stored name and target carefully: a different name denotes a different relationship, while a conflicting target or width for an existing end is rejected. Returning active relationships get their BAG declarations back before scripts run. A `link` permits at most one target and `links` permits a collection; neither imposes a per-script minimum. Final model minimums are checked on affected and newly created records.

Pass a policy to `withMigratedDiskStore`:

```kotlin
val cleanup = MigrationCleanupPolicy(
    removeObsoleteScalarDeclarations = true,
    purgeObsoleteData = false,
    isClientProperty = { owner, field -> owner == "Issue" && field.startsWith("custom_") }
)
```

- Use the same `isClientProperty` policy on every launch. The predicate receives the declaring type and stored name. Client indexes protect their backing fields, including inherited ones. For a relationship, protecting either endpoint BAG protects the direction.
- Set `removeObsoleteScalarDeclarations = false` to retain declarations with obsolete requirements relaxed. This does not disable cleanup of obsolete application indexes. Reusing a field name requires compatible data.
- **Only set `purgeObsoleteData = true` on an intentional `MIGRATE_EXISTING` launch.** After scripts, it scans application records and deletes obsolete values (including undeclared values retained by earlier migrations), unreferenced obsolete payloads, obsolete relationships and records belonging to removed types. A script can read or rewrite historical values before this purge. Do not enable it until later releases no longer need those historical inputs. It does not securely erase storage pages.
- Pending scripts, data removal and completed IDs commit together. Declaration cleanup and index builds happen afterward. If those later steps fail, retry the same migration; committed scripts are not replayed.

```sh
scheduled=$(mktemp -d)
"$demo" scheduled-indexes seed "$scheduled"
"$demo" scheduled-indexes prepare "$scheduled"  # expected duplicate on the second index
"$demo" scheduled-indexes open "$scheduled"     # expected refusal: project index missing
"$demo" scheduled-indexes repair "$scheduled"
"$demo" scheduled-indexes open "$scheduled"
```

The target adds required `project` and `scope` to existing issues. The script fills both before DNQ commits the stronger constraints with script completion. Two unique indexes follow outside that transaction: `(scope, reviewer BY VALUE)` succeeds, then `(scope, project BY VALUE)` fails on a duplicate.

`repair` supplies a new script to split the duplicate. The original script stays complete. The launcher checks that the first index keeps its physical ID and that ordinary DNQ filters use both indexes after recovery. `open` reruns neither script.

When a required scalar or directed link becomes optional, DNQ relaxes it before scripts run, in their transaction. `setString(name, null)` and `setLink(link, null)` can then clear the corresponding values. A later constraint failure rolls those edits and the relaxation back together.

## Fresh BY VALUE reviewer index

Use a fresh directory. This scenario starts with one native unique index over `(scope, reviewer BY VALUE)`.

```sh
reviews=$(mktemp -d)
"$demo" by-value create "$reviews"
"$demo" by-value clear "$reviews"
"$demo" by-value open "$reviews"
```

`create` assigns reviewers through ordinary DNQ writes and rejects a duplicate reviewer/scope pair. `clear` removes the reviewer from `ISSUE-42`. `open` confirms that the former key stays empty and the other assignments remain queryable. Each launch reports the exact native index executed by the ordinary DNQ filter and compares the resulting entity IDs with an independent scan. The index includes nulls: at most one issue per scope can have no reviewer.

## Prepare BY VALUE on a populated store

Use a separate fresh directory. `seed` creates the same optional reviewer link and integer scope, but no application index or complementary helper. `prepare` builds the unique native index over those committed keys outside a transaction and checks its definition before releasing the application.

```sh
populated=$(mktemp -d)
"$demo" by-value seed "$populated"
"$demo" by-value prepare "$populated"
"$demo" by-value clear "$populated"
"$demo" by-value open "$populated"
```

`prepare` keeps the original Issue identities. Ordinary startup does not create a missing index. The subsequent launches query through the same native index and confirm that the cleared key stays absent.

## Prepare BY VALUE after scalar cleanup

Use a fresh directory. V1 starts with duplicate reviewer/scope keys and no native index. The V2 cleanup moves `ISSUE-17` to scope 2, then the index build fails on a remaining duplicate. The cleanup and its completion ID stay committed even though services do not start.

```sh
cleanup=$(mktemp -d)
"$demo" by-value-after-scripts seed "$cleanup"
"$demo" by-value-after-scripts prepare "$cleanup"  # expected to fail on the remaining duplicate
"$demo" by-value-after-scripts repair "$cleanup"
"$demo" by-value-after-scripts prepare "$cleanup"
"$demo" by-value-after-scripts open "$cleanup"
```

`repair` confirms the completed cleanup survived, then makes an ordinary V1 write to move the remaining duplicate to scope 3. The second `prepare` builds and verifies the native index without rerunning the cleanup. `open` confirms ordinary DNQ queries use it on restart.

## Add and index a reviewer link in one upgrade

Use a fresh directory. V1 contains Issues and Reviewers but no reviewer link. `prepare` backfills the new link, commits the assignments, and then builds the BY VALUE index. A duplicate reviewer/scope key blocks startup after the backfill commits.

```sh
indexed_link=$(mktemp -d)
"$demo" by-value-backfill seed "$indexed_link"
"$demo" by-value-backfill prepare "$indexed_link"  # expected to fail on a duplicate
"$demo" by-value-backfill repair "$indexed_link"
"$demo" by-value-backfill prepare "$indexed_link"
"$demo" by-value-backfill open "$indexed_link"
```

`repair` uses the ordinary unindexed V2 model to change one existing scope. The second `prepare` and normal `open` report zero backfill and observer executions, preserve the original Issue identities, and observe ordinary DNQ queries using the native index.

## Build BY VALUE after transactional first-use link creation

Repeat the `seed`, failed `prepare`, `repair`, `prepare`, and `open` commands above with a new directory and `by-value-first-use`. No script predeclares a grant. Its first `setLink` creates the link inside the writer transaction. The new layout, assignments, and script IDs commit together; the index is built and verified **after** that commit.

The remaining duplicate blocks services, not the already committed link changes. After an ordinary unindexed V2 repair, retry skips both scripts and normal reopen uses the verified index.

These index examples do not replace a helper-backed index, enable data purging or adopt databases populated before XD-1293.
