/**
 * Copyright 2006 - 2026 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jetbrains.exodus.migrate

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.*
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.PersistentStoreTransaction

/** The source must remain open, preflighted and unchanged since copy under exclusive store access. */
internal fun verifyTypedNonBlobMigration(
    source: PersistentEntityStore, target: YTDBDatabaseProvider, copy: TypedMigrationCopyResult
) = verifyTypedNonBlob(source, copy) { verify ->
    target.withTypedVerificationTarget(verify)
}

/** Uses the current native view without taking ownership of the supplied transaction. */
internal fun verifyTypedNonBlobMigration(
    source: PersistentEntityStore, target: YTDBStoreTransaction, copy: TypedMigrationCopyResult
) = verifyTypedNonBlob(source, copy) { verify -> verify((target as YTDBStoreTransactionImpl).activeYtdbSession()) }

private fun verifyTypedNonBlob(
    source: PersistentEntityStore, copy: TypedMigrationCopyResult,
    withTarget: ((DatabaseSessionEmbedded) -> Unit) -> Unit
) {
    try {
        source.withTypedSourceRead { tx ->
            val sourceTx = tx as PersistentStoreTransaction
            val sequences = migrationSequenceState(source, sourceTx, typed = true)
            withTarget { verifyTypedNonBlob(sourceTx, it, copy, sequences) }
        }
    } catch (failure: Throwable) {
        throw safeTypedMigrationFailure(failure)
    }
}

internal fun verifyTypedNonBlob(
    source: PersistentStoreTransaction, session: DatabaseSessionEmbedded, copy: TypedMigrationCopyResult,
    sequences: Map<String, Long>
) = NativeNonBlobCheck(source, session, copy).verify(sequences)

private class NativeNonBlobCheck(
    private val source: PersistentStoreTransaction, private val session: DatabaseSessionEmbedded,
    private val copy: TypedMigrationCopyResult
) {
    private val schema = checkNotNull(session.metadata.immutableSchemaSnapshot)
    private val correspondence = copy.stats.xEntityIdToOEntityId
    private val mappings = copy.settings.mappings

    fun verify(sequences: Map<String, Long>) {
        checkTypedCopy(sequences == sequenceState(session), "Persisted sequence state differs")
        val types = source.entityTypes.toSet()
        val actual = session.schema.classes.asSequence()
            .filter { it.isVertexType && it.name != Vertex.CLASS_NAME }
            .map { it.name }.toSet()
        checkTypedCopy(types == actual, "Entity types differ")
        var visited = 0L
        for (type in types) {
            requireTypedCopyUninterrupted()
            val clazz = schema.getClass(type)
            checkTypedCopy(clazz?.getProperty(LOCAL_ENTITY_ID_PROPERTY_NAME)?.type == PropertyType.LONG,
                "Target identity schema differs")
            checkTypedCopy(clazz?.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)?.toIntOrNull() ==
                source.store.getEntityTypeId(source, type, false), "Stored class ID differs")
            val entities = source.getAll(type)
            checkTypedCopy(entities.size() == session.countClass(type, false), "Entity count differs")
            for (entity in entities) {
                requireTypedCopyUninterrupted()
                val site = "entity ${entity.id.typeId}:${entity.id.localId}"
                val record = loadTypedMigrationRow(session, copy, entity, type)
                verifyProperties(entity, record, site)
                verifyLinks(entity, record, site)
                visited++
            }
        }
        checkTypedCopy(visited == correspondence.size.toLong(), "Correspondence size differs")
    }

    private fun verifyProperties(entity: Entity, record: EntityImpl, site: String) {
        val names = entity.propertyNames.toSet()
        val blobSizes by lazy {
            entity.blobNames.mapTo(HashSet()) {
                YTDBVertexEntity.blobSizeProperty(mappings.destination(entity.type, MigrationFieldKind.BLOB, it))
            }
        }
        fun literalMarker(key: String) =
            key in names && mappings.destination(entity.type, MigrationFieldKind.PROPERTY, key) == key

        for (original in names) {
            requireTypedCopyUninterrupted()
            val name = mappings.destination(entity.type, MigrationFieldKind.PROPERTY, original)
            val context = "Scalar at $site"
            val sourceValue = entity.getProperty(original)
            val replacement = mappings.explicitReplacement(entity.type, original, sourceValue)
            if (name == original && replacement == null &&
                (name in YTDBVertexEntity.IGNORED_PROPERTY_NAMES ||
                    YTDBVertexEntity.IGNORED_SUFFIXES.any { name.endsWith(it) } ||
                    YTDBVertexEntity.blobHashProperty(name).let {
                        literalMarker(it) && visiblePresence(record, it, context)
                    } ||
                    YTDBVertexEntity.blobSizeProperty(name).let {
                        (literalMarker(it) || it in blobSizes) && visiblePresence(record, it, context)
                    })
            ) continue
            val expected = replacement ?: sourceValue
            val kind = if (expected is ComparableSet<*>) EMBEDDEDSET
                else PropertyTypeInternal.getTypeByValue(expected)
            checkTypedCopy(kind in scalarKinds, "$context has unsupported source kind")
            requireStoredKind(record, name, kind!!, context)
            val actual = record.getProperty<Any>(name)
            checkTypedCopy(matchesProperty(expected, actual, replacement != null), "$context differs")
        }
    }

    private fun verifyLinks(entity: Entity, record: EntityImpl, site: String) {
        for (original in entity.linkNames) {
            requireTypedCopyUninterrupted()
            val name = mappings.destination(entity.type, MigrationFieldKind.LINK, original)
            val edge = schema.getClass(name.asEdgeClass)
            checkTypedCopy(edge != null && edge.isEdgeType && edge.allSubclasses.isEmpty(),
                "Link class unavailable or not a leaf at $site")
            // Same immutable schema and canonical label as the pinned native traversal.
            val keys = VertexEntityImpl.getAllPossibleEdgePropertyNames(schema, Direction.OUT, edge!!.name)
            checkTypedCopy(!keys.isNullOrEmpty(), "Link adjacency is unbounded at $site")
            val expected = HashMap<RID, Endpoint>()
            val endpoints = entity.getLinks(original).iterator()
            while (endpoints.hasNext()) {
                requireTypedCopyUninterrupted()
                val id = checkNotNull(endpoints.nextId())
                val targetType = try {
                    source.getEntity(id).type
                } catch (_: EntityRemovedInDatabaseException) {
                    continue
                }
                expected[correspondence.getValue(id).asOId()] = Endpoint(targetType, id.localId)
            }
            verifyOutgoingEndpoints(record, keys!!, expected, site)
        }
    }

    private fun verifyOutgoingEndpoints(
        record: EntityImpl, keys: List<String>, expected: Map<RID, Endpoint>, site: String
    ) {
        val actual = HashSet<RID>()
        var present = false
        for (key in keys) {
            requireTypedCopyUninterrupted()
            if (!visiblePresence(record, key, "Link at $site")) continue
            present = true
            checkTypedCopy(record.getPropertyTypeInternal(key) == LINKBAG,
                "Link adjacency has incompatible stored kind at $site")
            // Read only the visible bag and its stored pairs. Do not resolve records during this pass.
            val bag = record.getPropertyInternal<Any>(key, false)
            checkTypedCopy(bag is LinkBag, "Link adjacency has incompatible stored kind at $site")
            for (pair in bag as LinkBag) {
                requireTypedCopyUninterrupted()
                pair.validateEdgePair()
                val rid = pair.secondaryRid()
                checkTypedCopy(rid in expected, "Link endpoints differ at $site: unexpected identity")
                actual.add(rid)
            }
        }
        checkTypedCopy(present == expected.isNotEmpty(), "Link adjacency presence differs at $site")
        checkTypedCopy(expected.keys == actual, "Link endpoints differ at $site: missing identity")
        for (rid in actual) {
            requireTypedCopyUninterrupted()
            val match = expected.getValue(rid)
            val row = session.load<DBRecord>(rid) as? EntityImpl
            checkTypedCopy(row is Vertex && row.identity == rid && row.schemaClass?.name == match.type,
                "Link endpoint vertex or class differs at $site")
            checkTypedCopy(readIdentity(checkNotNull(row), "Link endpoint identity at $site") == match.local,
                "Link endpoint identity differs at $site")
        }
    }
}

internal fun loadTypedMigrationRow(
    session: DatabaseSessionEmbedded, copy: TypedMigrationCopyResult, entity: Entity, type: String
): EntityImpl {
    val id = entity.id
    val rid = copy.stats.xEntityIdToOEntityId.getValue(id).asOId()
    val site = "entity ${id.typeId}:${id.localId}"
    checkTypedCopy((rid as RecordIdInternal).isValidPosition, "Invalid record ID at $site")
    val loaded = session.activeTransaction.loadRecord(rid)
    val vertex = (loaded as? EntityImpl)?.asVertexOrNull()
    checkTypedCopy(vertex != null, "Vertex unavailable at $site")
    val record = vertex as EntityImpl
    checkTypedCopy(record.schemaClass?.name == type && record.identity == rid &&
        readIdentity(record, "Stored identity at $site") == id.localId, "Stored identity differs at $site")
    return record
}

private data class Endpoint(val type: String, val local: Long)

private fun readIdentity(record: EntityImpl, context: String): Long? {
    requireStoredKind(record, LOCAL_ENTITY_ID_PROPERTY_NAME, LONG, context)
    return record.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)
}

private val scalarKinds = setOf(
    BOOLEAN, BYTE, SHORT, INTEGER, LONG, FLOAT, DOUBLE, STRING, DECIMAL, DATE, DATETIME, EMBEDDEDSET
)

private fun visiblePresence(record: EntityImpl, name: String, context: String): Boolean {
    checkTypedCopy(record.checkPropertyAccess(name), "$context is not readable")
    return record.hasProperty(name)
}

private fun requireStoredKind(record: EntityImpl, name: String, kind: PropertyTypeInternal, context: String) {
    checkTypedCopy(visiblePresence(record, name, context), "$context is absent")
    checkTypedCopy(record.getPropertyTypeInternal(name) == kind, "$context has incompatible stored kind")
}

private fun sequenceState(session: DatabaseSessionEmbedded): Map<String, Long> {
    val values = linkedMapOf<String, Long>()
    val rows = session.query("SELECT FROM OSequence")
    withTypedRelease(rows::close, TypedReleaseKind.VERIFICATION_ROWS_CLOSE) {
        for (result in rows) {
            val record = result.asEntity() as EntityImpl
            requireStoredKind(record, "name", STRING, "Sequence name")
            requireStoredKind(record, "value", LONG, "Sequence value")
            val name = checkNotNull(record.getProperty<String>("name"))
            val value = checkNotNull(record.getProperty<Long>("value"))
            checkTypedCopy(values.put(name, value) == null, "Duplicate persisted sequence")
        }
    }
    return values
}

private fun matchesProperty(expected: Comparable<*>?, actual: Any?, replaced: Boolean): Boolean {
    if (replaced) return expected == actual
    return when (expected) {
        is String -> actual is String && (expected == actual || migrationStringRoundTrip(expected) == actual)
        is ComparableSet<*> -> {
            val values = (actual as? Set<*>)?.toSet() ?: return false
            val original = expected.toSet()
            original == values || original.mapTo(HashSet()) {
                if (it is String) migrationStringRoundTrip(it) else it
            } == values
        }
        else -> {
            @Suppress("UNCHECKED_CAST")
            (expected as Comparable<Any>?)?.let { actual != null && it.compareTo(actual) == 0 } ?: (actual == null)
        }
    }
}
