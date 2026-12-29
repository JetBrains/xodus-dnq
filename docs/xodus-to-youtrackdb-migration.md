# Xodus → YouTrackDB Migration

This document describes the ongoing migration of xodus-dnq's storage backend from [Xodus](https://github.com/JetBrains/xodus) to **YouTrackDB** (a JetBrains fork of OrientDB), accessed via the Apache TinkerPop Gremlin graph traversal API.

## Related Codebases

| Codebase | Location | Role |
|---|---|---|
| xodus-dnq master (Xodus-based) | `~/code/xodus-dnq-branches/master` | Original branch this diverged from |
| Xodus database | `~/code/xodus` | Original storage engine (being replaced) |
| YouTrackDB | `~/code/youtrackdb` | New storage engine (OrientDB fork) |

## Why the Migration

YouTrackDB is a graph database that natively models entities as vertices and relationships as edges. This aligns better with the DNQ entity/link model than a key-value store, and allows using Gremlin as a standard, well-supported query language instead of Xodus-specific iterables.

## Structural Changes vs Master

### Module Count: 4 → 10

`master` has 4 modules and takes everything storage-related from external Xodus JARs (`xodus-entity-store`, `xodus-query`, `xodus-utils`, `xodus-environment` at version 3.0.86). This branch adds 6 new modules and drops the Xodus runtime dependency entirely:

| New module | Origin / purpose |
|---|---|
| `dnq-entity-store` | The new YouTrackDB backend (no equivalent in master) |
| `dnq-query` | Copied from `xodus-query`, extended with `YouTrackDbSchemaInitializer` and Gremlin query translation |
| `dnq-utils` | Copied from `xodus-utils` (Caffeine caches, data structures) |
| `dnq-xodus-open-api` | Thin stubs of Xodus API types still referenced by upper layers |
| `dnq-crypto` / `dnq-compress` | Copied from Xodus to eliminate the runtime dependency |
| `dnq-migrate` | Entirely new — one-shot Xodus→YouTrackDB data migrator |

`java-8-time` from master is not yet present in this branch.

The Xodus interfaces still used as API contracts (e.g. `PersistentEntityStore`, `EntityId`, `EntityIterable`) are kept as lightweight stubs inside `dnq-xodus-open-api`.

### High-Level Comparison Table

| Aspect | `master` | `adopt-youtrackdb` |
|---|---|---|
| Storage backend | Xodus `PersistentEntityStoreImpl` (B+tree/Patricia trie, file-based KV) | YouTrackDB `YTDBPersistentEntityStore` (graph DB, Gremlin API) |
| Xodus as dependency | `org.jetbrains.xodus:*:3.0.86` (external) | No runtime Xodus dependency; select APIs copied in-tree |
| Query engine | `xodus-query` external JAR, `QueryEngine` against Xodus iterables | `dnq-query` module in-tree, `GremlinQuery`/`GremlinBlock` against YTDB traversals |
| Entity ID type | `PersistentEntityId` (typeId + localId integers) | `RIDEntityId` (wraps YouTrackDB `RID`; also stores classId/localId for compat) |
| Entity storage | Xodus `PersistentEntity` backed by BTree stores | `YTDBVertexEntity` backed by a YouTrackDB graph vertex |
| Link storage | Xodus internal link tables in BTree stores | Typed YouTrackDB edges qualified by declaring class and stored link name |
| Schema management | Schema-less; DNQ metadata tracked in `ModelMetaDataImpl` only | The DNQ DISK runner installs or verifies the modeled native classes, fields, links and indexes before startup |
| Transaction type | `PersistentStoreTransaction` wrapping Xodus `Environment` transaction | `YTDBStoreTransactionImpl` wrapping `YTDBGraph` / `DatabaseSessionEmbedded` |
| `TransientEntityStoreImpl.persistentStore` type | `PersistentEntityStore` (Xodus interface) | `YTDBPersistentEntityStore` (concrete YTDB class) |
| Session management | `ContextualEnvironment` always knows current thread's transaction | `ThreadLocal<YTDBStoreTransaction>` in `YTDBPersistentEntityStore` |
| Encryption | First-class cipher support in `EnvironmentConfig` | `YTDBDatabaseParams.withEncryptionKey()` / `withHexEncryptionKey()` |

## Entity ID Backward Compatibility

Xodus used integer `(typeId, localEntityId)` pairs as entity IDs. The YTDB backend maintains this for compatibility:
- Each modeled vertex class stores `classId` metadata (integer type ID); each vertex stores its `localEntityId` property
- `YTDBSchemaBuddy` manages sequences for both; `CLASS_ID_SEQUENCE_NAME = "sequence_classId"` and per-class `localEntityIdSequenceName`
- `RIDEntityId` is the native YTDB entity ID (wraps `RID`)
- `PersistentEntityId` ↔ `RIDEntityId` lookup goes through `YTDBSchemaBuddy.resolveEntityIdOrNull()`

## Link Storage Convention

Modeled links are stored as typed YouTrackDB graph edges with labels qualified by the declaring source class and stored link name. Relationship indexes use `BY VALUE` on the outgoing link bag to index the target record ID directly.

## YouTrackDB Dependency

YouTrackDB is pulled from JetBrains team Maven repositories:
```
https://central.sonatype.com/repository/maven-snapshots
https://packages.jetbrains.team/maven/p/xodus/youtrackdb-daily
```
The version pin lives in `dnq-entity-store/build.gradle.kts` as `ytdbVersion`. The key artifact is `io.youtrackdb:youtrackdb-core`.

### Query-result-cache experiment

On `adopt-youtrackdb-enable-query-cache`, DNQ defaults the JVM-global
`QUERY_TX_RESULT_CACHE_ENABLED` flag to `true` when `YTDBDatabaseParams` initializes,
unless the host has already set it explicitly. The pinned core reads this global
flag, not a database option. No per-database enablement is required or supported;
the cache contents themselves belong to individual transactions.

For A/B runs, launch a fresh application or test-worker JVM with
`-Dyoutrackdb.query.txResultCache.enabled=true` or
`-Dyoutrackdb.query.txResultCache.enabled=false`. Set the argument on the JVM that
opens the database, not only on a Gradle launcher or daemon. A programmatic
`GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED.setValue(...)` before DNQ
parameter initialization is also preserved. Later database opens do not reset
the global choice. A database `configBuilder` cannot override this policy, and
the pinned core does not load this flag from an environment variable.

This branch is for disposable performance-test databases. It does not repair
known stale-result, failed-read retention or cache-cost concerns, change Gremlin
translation, or establish a performance improvement. Cache hits can also omit
execution plans. Measurement fixtures explicitly disable caching for their
transactions; functional coverage retains explicit cache-on/off execution.

Verification found a known core defect: after a committed matching record is
deleted, repeating a fully consumed cached `SELECT` can throw
`Record is not bound to the current session` from `DeltaBuilder.buildForRecord`.
The cache-off control succeeds. The new mixed-query mutation regression is
explicitly ignored at the user's request for this evaluation branch; its two
MATCH-parameter cases remain in the source. This is an experimental exception,
not a core fix or validation that enabling the cache is safe.

TeamCity now runs `build --continue` and then a separate success-only `publish`
step. Harmless CI smoke builds verified that failed verification skips the second
step and successful verification runs it; no application artifacts were published
by those smoke builds.

---

## NodeBase Query Tree

Both branches share the same abstract `NodeBase` root (`jetbrains.exodus.query.NodeBase`), but the class hierarchies and execution models are fundamentally different.

### Master — many specialised subclasses, direct `EntityIterable` composition

The master branch (via external `xodus-query` JAR) has ~15 concrete node types, each directly calling a specific Xodus transaction method in its `instantiate()` override:

| Class | What `instantiate()` calls |
|---|---|
| `GetAll` | `queryEngine.instantiateGetAll(entityType)` |
| `PropertyEqual` | `txn.find(entityType, name, value)` |
| `PropertyRange` | `txn.find(entityType, name, min, max)` |
| `PropertyNotNull` | `txn.findWithProp()` / `txn.findWithBlob()` |
| `PropertyContains` | `txn.findContaining(entityType, name, value, ignoreCase)` |
| `PropertyStartsWith` | `txn.findStartingWith(entityType, name, prefix)` |
| `LinkEqual` | `txn.findLinks(entityType, entity, linkName)` |
| `LinkNotNull` | `txn.findWithLinks(entityType, linkName)` |
| `GetLinks` | `entity.getLinks(linkName)` |
| `And` (CommutativeOperator) | `queryEngine.intersectAdjusted(left, right)` |
| `Or` (CommutativeOperator) | `queryEngine.unionAdjusted(left, right)` |
| `Minus` (BinaryOperator) | `queryEngine.excludeAdjusted(left, right)` |
| `Concat` (BinaryOperator) | `queryEngine.concatAdjusted(left, right)` |
| `UnaryNot` (UnaryNode) | throws — must be optimised away before execution |
| `SortByProperty` (Sort/UnaryNode) | `sortEngine.sort(entityType, propName, iterable, ascending)` |
| `SortByLinkProperty` (Sort/UnaryNode) | `sortEngine.sortByLinked(...)` |
| `Wildcard`, `ConversionWildcard` | used only in optimisation rule pattern-matching, never executed |

The tree is evaluated bottom-up by recursively calling `instantiate()`. The result of every node is an `Iterable<Entity>` (a lazy Xodus `EntityIterable`). Binary nodes combine two iterables with set operations; sort nodes wrap an iterable.

```
And.instantiate()
  left  → PropertyEqual.instantiate() → txn.find("Person", "name", "John")  → EntityIterable
  right → PropertyNotNull.instantiate() → txn.findWithProp("Person", "age") → EntityIterable
  → queryEngine.intersectAdjusted(left, right)  →  EntityIterable (lazy intersection)
```

### This branch — three generic node types, Gremlin traversal compilation

The `NodeBase` subclass hierarchy is collapsed to **three generic, reusable node types** in `dnq-query/src/main/kotlin/jetbrains/exodus/query/`:

| Class | Role |
|---|---|
| `LeafNode(query: GremlinQuery)` | Wraps a single `GremlinBlock` condition (or the `All`/`None` singletons) |
| `UnaryNode(child, shortName, op: (GremlinBlock) -> GremlinBlock)` | Applies a transformation function to the child's block (e.g. `::Not`) |
| `BinaryNode(left, right, commutative, shortName, combineQuery: (GremlinBlock, GremlinBlock) -> GremlinBlock)` | Combines two children's blocks with a function (e.g. `::And`, `::Or`, `::AndThen`) |

The key method is now **`getQuery(): GremlinQuery`** (instead of `instantiate()`). `instantiate()` still exists but just calls `getQuery()` and executes the resulting traversal:

```kotlin
// LeafNode
fun instantiate(...) = YTDBEntityIterable.query(
    txn, query.then(GremlinBlock.HasLabel(entityType))
)
```

Concrete query node variants are created by `NodeFactory` (a Kotlin object), which wires up the appropriate `GremlinBlock` constructors as lambda arguments:

```
NodeFactory.and(left, right)
  → BinaryNode(left, right, commutative=true, "and", combineQuery=::And)

BinaryNode.getQuery()
  → leftCondition.combineBinary(rightCondition, ::And)
  → GremlinQuery.Where(GremlinBlock.And(leftBlock, rightBlock))
```

### Old node → new GremlinBlock mapping

| Old node (master) | New `GremlinBlock` (this branch) |
|---|---|
| `GetAll` | `GremlinBlock.All` (singleton) |
| `PropertyEqual(name, null)` | `GremlinBlock.PropNull(name)` |
| `PropertyEqual(name, value)` | `GremlinBlock.PropEqual(name, value)` |
| `PropertyNotNull(name)` | `GremlinBlock.PropNotNull(name)` |
| `PropertyRange(name, min, max)` | `GremlinBlock.PropInRange(name, min, max)` |
| `PropertyContains(name, v, ignoreCase)` | `GremlinBlock.MatchStringProp(name, Substring, v, isCollection = false)` |
| `PropertyStartsWith(name, v, ignoreCase)` | `GremlinBlock.MatchStringProp(name, Prefix, v, isCollection = false)` |
| `LinkEqual(name, entityId)` | `GremlinBlock.HasLinkTo(name, rid)` |
| `LinkNotNull(name)` | `GremlinBlock.HasLink(name)` |
| `And` | `GremlinBlock.And(left, right)` via `BinaryNode(..., ::And)` |
| `Or` | `GremlinBlock.Or(left, right)` via `BinaryNode(..., ::Or)` |
| `Minus` | `GremlinBlock.Not` + `And` composition |
| `UnaryNot` | `GremlinBlock.Not(block)` via `UnaryNode(..., ::Not)` |
| `SortByProperty` | `GremlinBlock.Sort(ByProp(name), direction)` via `LeafNode` |
| `SortByLinkProperty` | `GremlinBlock.Sort(ByLinked(link, prop), direction)` via `LeafNode` |
| `GetLinks` / link traversal | `GremlinBlock.OutLink` / `InLink` → `GremlinQuery.FollowLink` |
| `LinksEqualDecorator` | `GremlinQuery.NestedCondition` (see below) |
| `Wildcard`, `ConversionWildcard` | Removed — no longer needed |

The case-mode parameters shown in the master APIs above are not retained on this branch.
Remove the former `ignoreCase` argument from `findContaining`, the `NodeFactory` string factories,
and property-reference String `contains`; `MatchStringProp` no longer accepts `caseSensitive`.
Scalar predicates retain declared-schema collation and native predicate pushdown; standard DNQ
string properties use case-insensitive collation. `HasElement` compares String set elements
case-insensitively, independently of schema collation, while preserving non-String equality.

### LinksEqualDecorator → GremlinQuery.NestedCondition

In master, `LinksEqualDecorator` was a specialised `NodeBase` that expressed: *"find entities of type X where the entity linked via `linkName` satisfies sub-query `decorated`"*. It was also an optimisation hint: when `And` detected a `LinksEqualDecorator` child it substituted the naive intersection with Xodus's native `EntityIterableBase.findLinks()` index operation (which is cheaper than intersecting two full iterables). It also handled polymorphism explicitly by iterating over all subtypes of the linked entity type and unioning the results.

```kotlin
// master — KProperty1.matches() creates a LinksEqualDecorator:
LinksEqualDecorator(linkName = "contact", decorated = <sub-query>, linkEntityType = "Contact")

// And.instantiate() detects it and calls the optimised path:
((EntityIterableBase) selfInstance).findLinks(decorator.instantiateDecorated(...), decorator.getLinkName())
```

In this branch the equivalent is **`GremlinQuery.NestedCondition`**, created directly inside `KProperty1.matches()` in `NodeBaseOperations.kt`:

```kotlin
// adopt-youtrackdb — matches() creates a NestedCondition:
LeafNode(
    GremlinQuery.NestedCondition(
        structure = listOf(linkName),   // the link path to follow
        condition = subQueryCondition   // the condition to apply on the linked vertex
    )
)
```

`NestedCondition` is a `GremlinQuery.Condition` that compiles to a Gremlin `where()` clause. It folds the `structure` list into a chain of `OutLink` traversals and appends the sub-condition:

```kotlin
GremlinBlock.Where(
    structure.fold(GremlinBlock.All as GremlinBlock) { a, b -> a.andThen(GremlinBlock.OutLink(b)) }
             .andThen(condition.asBlock())
)
// → .where(__.out("<linkName>_link").<condition>)
```

Key differences from `LinksEqualDecorator`:

| Aspect | `LinksEqualDecorator` (master) | `NestedCondition` (this branch) |
|---|---|---|
| Mechanism | Calls `EntityIterableBase.findLinks()` — a dedicated Xodus index operation | Emits a Gremlin `where(__.out(...))` sub-traversal — natural to the graph model |
| Optimisation | Special-cased inside `And.instantiate()` to avoid naive intersection | No special case needed; Gremlin's graph engine handles it natively |
| Polymorphism | Explicitly unions results across all subtypes via recursive `instantiateDecorated()` | Not needed — `out(edgeLabel)` traversal returns all linked vertices regardless of type |
| Multi-hop | Only single-link | `structure: List<String>` supports a chain of links (though currently only single links are created) |

The old commented-out code in `NodeBaseOperations.kt` (`matches()`) still shows the direct swap:
```kotlin
// return LinksEqualDecorator(getDBName(entityKClass), node, ...)  // old
return LeafNode(GremlinQuery.NestedCondition(listOf(getDBName(entityKClass)), condition))  // new
```

### GremlinQuery sealed class

`GremlinQuery` assembles the final Gremlin traversal. Key subtypes:
- `Condition` (abstract) — a filter that can be combined; concrete variants `Where(block)`, `ByIds(rids)`, `NestedCondition`
- `Labeled(inner, label)` — adds `hasLabel(entityType)` to any inner query
- `AndThen(inner, block)` — appends a generic block to an inner query
- `Slice` / `SortBy` / `Order` / `ReversedOrder` / `FollowLink` — chained wrappers
- `UnionAll(subqueries)` — union of multiple independent queries

`GremlinQuery.start(gs)` returns a live `GraphTraversal<*, YTDBVertex>` that is streamed lazily through the Gremlin engine inside YouTrackDB.

---

## Import a Xodus snapshot into a new DNQ store

The former path-only `migrateXodusToOrient` command is no longer available. Run an application command with `dnq-migrate` on its classpath and register the model, plugins and index settings for the release that can read the snapshot. DNQ creates the target itself; importing into an existing YouTrackDB database, even an empty one, is not supported. This does not make a YouTrackDB database populated before XD-1293 eligible for adoption.

Stop source writers and keep exclusive custody of both paths through acceptance. Work on a protected Xodus snapshot with its matching blob vault, not the only copy. `proceedDataRestoreAtAnyCost` defaults to `true`, allowing Xodus startup recovery even when it cannot restore some data. Opening Xodus can change the snapshot even in standalone preflight or with this option disabled. Import never moves, deletes or retires the source.

```kotlin
import jetbrains.exodus.migrate.FreshDiskTarget
import jetbrains.exodus.migrate.XodusImportOptions
import jetbrains.exodus.migrate.XodusSource
import jetbrains.exodus.migrate.importXodus
import kotlinx.dnq.migration.DiskStartupAssurances

val source = XodusSource(xodusWorkingDirectory, "youtrack")
val target = FreshDiskTarget(
    stagingDirectory, "youtrack", user, password,
    DiskStartupAssurances(
        exclusiveTarget = true,
        unfilteredAdminAccess = true,
        safelyDecodableStorage = true,
    ),
)
val report = importXodus(
    source, target,
    scripts = releaseMigrationCatalog,
    options = XodusImportOptions(preflight = true),
    mapPropertyName = { name -> if (name == "oldTitle") "title" else name },
)
```

The target's base directory must already exist and the named database path must be absent. Match the exact existing Xodus store name, not just its environment directory. Use `preflightXodus(source, options, mapPropertyName)` for an advisory source-only report. Inline preflight is off by default and prevents target creation on blockers. It checks mapped names and scalar/set values but does not read all payload bytes, resolve all link targets or prove that application indexes will build.

### Typed renames and replacements

For rules scoped to a concrete source entity type and field kind, use the typed overload instead of `mapPropertyName`:

```kotlin
import jetbrains.exodus.migrate.*

val mappings = TypedMigrationMappings(
    names = mapOf(
        MigrationFieldKey("Issue", MigrationFieldKind.PROPERTY, "oldState") to "state",
        MigrationFieldKey("Issue", MigrationFieldKind.LINK, "assignedTo") to "assignee",
        MigrationFieldKey("Issue", MigrationFieldKind.BLOB, "oldBody") to "body",
    ),
    strings = mapOf(MigrationStringKey("Issue", "oldState", "waiting") to "pending"),
)
val options = XodusImportOptions(preflight = true, validateBlobs = true)
// For a standalone check instead: preflightXodus(source, mappings, options)
val report = importXodus(source, target, mappings, scripts = releaseMigrationCatalog, options = options)
```

Rules are snapshotted. They match exact **original** stored type and field names, without inheritance or chaining.
A value rule compares the original scalar string before conversion. It never rewrites set members, binary bytes
or TEXT contents. `BLOB` renames either kind of payload. Map both directions of a renamed pair, including
the concrete parent and child types for ownership. The importer translates stored ownership hints, not the
contents of arbitrary string properties. Use the model's stored names, not generated edge class names.

Destinations must exist in the registered model. Unmatched rules have no effect. Two different source properties,
payloads or links cannot be merged into the same slot on one record. Swapping names is possible if neither final
slot conflicts. An explicit replacement cannot be hidden behind a blob. `skipObsoleteData` does not permit a
matched rule to silently discard a value at an unknown destination.

Preflight remains **off by default**, including with typed mappings. It checks mapped row metadata and link
names without opening blob streams. Copy performs the required checks regardless of preflight or comparison
settings. With preflight off a late mapping error can leave earlier batches committed, but no usable baseline.
Do not run both standalone and inline preflight unless two scans are intended.

### Moving from the provider-based typed API

Keep `TypedMigrationMappings` and its rule keys. Replace `launchTypedMigration` and the open-store
`copyTypedMigration` / `checkTypedMigration` pair with `importXodus` and a `FreshDiskTarget`. Do not open or
pre-create the target. Checks now run inside the same import before the baseline, not through a handle returned
to the caller. For automatic discovery use `importXodusIfPresent(source, target, mappings, scripts, options)`;
only confirmed source absence returns `null` without accessing the target. An incorrect store name or failure
to read an existing source is not absence. The default batch size is 100 (edge batches count edges), and
`XodusSource.memoryUsagePercentage` defaults to 50. Set these explicitly to reproduce a different configuration.

### Payload failures and verification

`allowSourceBlobOpenFailure` defaults to `false`. Enable it only if loss of optional payloads is acceptable.
Only an unavailable source stream at open can be skipped. A required payload, invalid metadata, cancellation,
failure after opening a stream, length mismatch, corrupt TEXT, missing target when the source opens, or
different bytes still fail. An empty stream is a present value. A skipped source is tried again during requested
verification; a recovered stream requires a matching destination even if copy skipped it.

| `validateDataAfterMigration` | `validateBlobs` | Post-copy comparison |
|---|---|---|
| `true` | omitted or `true` | Ordinary data and payloads |
| `true` | `false` | Ordinary data only |
| `false` | `true` | Payloads only |
| `false` | omitted or `false` | Neither |

`verifyReciprocalLinks` is independent. Disabling comparison never disables copy-time validation or the final
schema, index and history checks. The payload comparison reads source bytes in chunks; writing still requires
one materialized payload, and the engine can materialize target bytes when reading.

Check `report.comparison` (non-blob data), `report.blobComparison` and `report.reciprocalVerification` separately.
`copiedProperties` and `copiedBlobs` count committed application values, not generated helpers. `verifiedBlobs`
counts matches. `skippedSourceBlobs` and `skippedVerificationBlobs` count separate acquisition failures.
An enabled payload comparison with any such skips is `INCOMPLETE`; a disabled one is `SKIPPED`, even if the
copy had omissions. An explicitly authorized incomplete import can commit a baseline. **Baseline completion
does not certify complete data.** Inspect the counts and `omissions` before accepting the target.

### What gets copied

- DNQ commits the modeled classes, fields (including generated fields), and typed links before copying any data. It preserves original entity IDs and saved counters, including reservations beyond the last live row. New model classes receive IDs above the source watermark.
- `mapPropertyName` must be pure and deterministic. It maps ordinary property names, not types, payload names or links. Colliding outputs and incompatible inputs fail. A same-name blob wins on a payload field; a collision on a scalar field fails. Sets are checked member by member; values that would merge distinct members fail.
- Binary and TEXT bytes are preserved. Classic Xodus can store empty TEXT as zero bytes; it stays empty, not null. A partial modified-UTF chunk header or body fails, even when comparison is off.
- Unknown types, values and links fail by default. `skipObsoleteData = true` explicitly permits omissions. It does not excuse known type conflicts, collisions, missing surviving required links or orphaned children. Findings report omission and warning counts by reason and stored name, with bounded example IDs and no raw values.
- Comparison defaults to enabled for both ordinary data and payloads. `verifyReciprocalLinks` defaults to `false` and independently checks the selected reciprocal relationships. Comparison alone can accept a faithful copy of asymmetric source links. DNQ never fabricates the missing inverse.
- Vertex and edge writes commit in bounded batches (default `entitiesPerTransaction = 100`). A completed copy is not ready until final constraints and application indexes are confirmed and the baseline is committed.

### Baseline and handoff

The supplied catalog is recorded as complete **without running its scripts**. Use the catalog for the model that can read the snapshot. If the data needs historical transformations, import into a compatible release first, then run ordinary `MIGRATE_EXISTING` with the later model and its additional scripts. Supplying the later catalog during import would skip those transformations.

After import confirms the baseline, start with `StaticStoreContainer.withMigratedDiskStore` in `OPEN_EXISTING` using the **same release, catalog and index settings**. Keep custody until runtime initialization succeeds before admitting services.

A failure before the baseline can leave a partial target. Do not retry at that path or try to initialize it with the normal launcher. Keep it for diagnosis or discard it explicitly and choose an absent destination. If the baseline commit outcome is uncertain, use the same release and catalog to reopen; `OPEN_EXISTING` can run pending scripts, so never substitute a later catalog during recovery. Import does not run services, repairs or automatic retries.

### Shaded Xodus Dependency

`dnq-migrate` must read the *source* Xodus database, so it depends on Xodus. To avoid package conflicts with the rest of this project it uses **shaded** Xodus JARs (`xodus-entity-store:3.1-dev-shaded`, `xodus-environment:3.1-dev-shaded`, etc.) whose packages are renamed to `jetbrains.shaded.exodus.*`. The target YouTrackDB store uses the normal non-shaded classes.

The selected `xodus-environment:3.1-dev-shaded` JAR has SHA-256
`127e01ae9bd007586688e20fb929f8ac9e5993b19bfbdea346da17b4280f80fc`.
On this runtime, source startup recovery can truncate or delete log tail segments. Backup
creation can fail while recovery continues. Disabling restore-at-any-cost does not always
force an abort. The traced abort branch also requires more than two affected blocks.
Do not assume unconditional recoverability or byte-for-byte source preservation. These limits
come from inspection of the selected JAR. No runtime corruption fixture establishes recovery
behavior for your source.
