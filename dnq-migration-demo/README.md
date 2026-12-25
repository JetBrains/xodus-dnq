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

`v1` refuses an existing target. `v2` and `repeat` refuse missing, unrelated or incomplete demo data before migration. This demonstrates the scalar upgrade path, not relationship migrations, application index changes, cleanup or legacy database adoption.
