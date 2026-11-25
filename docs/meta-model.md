---
layout: page
title: Build Meta-Model 
---
All persistent classes should be registered in `XdModel`, there are several ways to do it.
```kotlin
// 1. Register persistent class explicitly
XdModel.registerNode(User)

// 2. Scan Java-Classpath
XdModel.scanJavaClasspath()

// 3. Scan specific URLs
if (classLoader is URLClassLoader) {
    XdModel.scanURLs("URLClassLoader.urls", classLoader.urLs)
}
```

## Declaration capture

`captureTypeDeclaration` is an internal helper. Registration does not call it.
Call it only after registration completes and keep the hierarchy stable
while it runs. Supply current plain values from trusted input, not from
model getters that capture cannot safely call.

For example, `IndexChild` overrides `compositeIndices` to index the scalar
property `inherited` from `IndexParent`. Let `child` be the registered node
for `IndexChild`. Capture does not call the override. Supply an `INDEXES`
fact on the child with the known, current Kotlin property keys in index
order:

```kotlin
val indexes = INDEXES.at(child, ExplicitIndexFacts(arrayOf("inherited")))
```

Omit `INDEXES` when capture already knows the default, such as the empty
list from the base getter.

In this example, capture cannot safely call the database-name getter on
the parent scalar's storage delegate. Supply the current name from trusted
input as a `DATABASE_NAME` fact. Use the exact current slot in the parent's
map. Neither the child node nor a copy of the slot matches.

```kotlin
val parent = checkNotNull(child.parentNode)
val slot = parent.simpleProperties.getValue("inherited")
val databaseName = DATABASE_NAME.at(parent, "inherited_db", slot)
child.captureTypeDeclaration(indexes, databaseName)
```

`inherited` is the Kotlin key used to resolve the index field.
`inherited_db` is its database name, not an index key.

If capture can safely call the getter and it returns `null`, capture uses
the Kotlin property name. If capture reports a missing Kotlin name, supply
a current `KOTLIN_NAME` fact from trusted input at the parent slot instead
of `DATABASE_NAME`. Still pass `indexes`.

If capture already knows the database name, omit `DATABASE_NAME`. With only
the child index fact needed, use `child.captureTypeDeclaration(indexes)`.

### Whole-model capture

Use `captureTypeDeclaration` for one node's type, local scalars and indexes.
Use `XdModel.captureModelDeclarations` for a detached snapshot of all
registered declarations, including raw relationship endpoints and plugin
provenance. The snapshot is not a schema projection.

Finish registration before either call. Keep registration stable during
capture. Supply plain values that you have already evaluated from current,
trusted input. Do not read model getters that capture cannot safely call.
Attach property facts to the exact current slot on its registered host.

For example, let `a` be the registered host for `A::back`. Assume there are
no registered plugins. Capture cannot safely call the link's opposite
getter. Opposite property identity for `A::back` is the only missing fact.
This call throws `MissingDeclarationFact` for that slot and returns no
snapshot:

```kotlin
XdModel.captureModelDeclarations()
```

Suppose trusted input identifies `B::q` as the raw opposite property. Pass
that identity on a fresh call, even if there is no registered reverse
slot. Capture records the supplied identity without looking up a reverse
slot. Address the fact to `a` and its current `back` slot, not to `B`:

```kotlin
val slot = a.linkProperties.getValue("back")
val opposite = OppositePropertyFact(DeclarationPropertyId("B", "q"))
val snapshot = XdModel.captureModelDeclarations(null, OPPOSITE_PROPERTY.at(a, opposite, slot))
```

The `null` traversal argument applies here because there are no registered
plugins. On each retry, supply all required current facts and, when plugins
are registered, current traversal evidence.

### Bounded schema target projection

A target schema describes the expected database classes and scalar properties.
`XdModel.declarationSchemaTarget` captures the registered declarations afresh
with the current facts you supply. It returns an internal, in-memory result
for natural types, which have their own database classes. It does not discover
live plugin traversal.

For example, finish registering natural types `P` and `S : P` and one plugin.
Keep registration stable during both calls. Suppose `facts` contains the
current trusted facts for the parent indexes and the scalar that the plugin
installs. `XdModel.declarationSchemaTarget(null, *facts)` throws
`MissingDeclarationFact` because the call lacks plugin traversal evidence.

Retry with `XdModel.declarationSchemaTarget(batch, *facts)` and pass all the
current facts again. The batch identifies the registered plugin at position
`0` and records its visit to `S::installed`. The visit matches no association
endpoint.

In this model, `P::original` declares a required string at database name
`shadow`. `S::replacement` declares an optional integer at the same name.
`S` uses the child declaration for the type of `shadow`. The requirement from
`P::original` still makes `shadow` mandatory and non-null on `S`.

| Class | Type of `shadow` | Mandatory | Not null |
| --- | --- | --- | --- |
| `P` | String | Yes | Yes |
| `S` | Integer | Yes | Yes |

Projection fails if a superclass or an endpoint of a selected association
has no projected class. The result does not include the associations it
checks. Projection does not evaluate predicates for conditional requirements.
It neither prepares the runtime nor applies a schema. The result does not
verify restart behavior or durability.
