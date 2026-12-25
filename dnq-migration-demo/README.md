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

## Many-to-many watcher membership removal

Use a fresh dedicated directory. Both `Issue.watchers` and `Watcher.watchedIssues` are collections.

```sh
memberships=$(mktemp -d)
"$demo" watchers v1 "$memberships"
"$demo" watchers v2 "$memberships"
"$demo" watchers repeat "$memberships"
```

`v2` removes Ada from `ISSUE-42`. Bea still watches `ISSUE-42`, and Ada still watches `ISSUE-99` alongside Cam. A second script and the application verify both named ends and the retained memberships. `repeat` verifies that neither script runs again.

These examples do not migrate application index definitions, erase data, or adopt databases populated before XD-1293.
