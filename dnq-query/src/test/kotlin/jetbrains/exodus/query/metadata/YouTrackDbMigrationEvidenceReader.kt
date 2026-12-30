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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.common.concur.TimeoutException as EngineTimeoutException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.exception.AcquireTimeoutException
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME as CLASS_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID

/**
 * The caller uses a session as the DNQ application user with the `admin` role.
 * No one adds security policies outside DNQ.
 * No other session changes the database from the start of the caller's transaction until the read returns.
 * The caller reads only undamaged stored records.
 * The caller must not serialize a record, for example with `toStream()`, and then undo a change to it
 * in the same transaction. The engine's read calls can disagree in that state.
 * The reader can report incorrect membership or reinstall an undone field.
 * Stored records must not contain embedded `EntitySerializable` values.
 * DNQ does not write these values. The engine runs their application code in the caller's transaction
 * when it decodes them.
 *
 * A storage load increases the session's loaded-record counter and can populate the session cache.
 * The reader does not write, flush, commit or roll back.
 */
internal class YouTrackDbMigrationEvidenceReader(private val reads: Reads = Reads()) {
    data class Request(val owner: String, val name: String)
    data class Physical(val collection: Int, val position: Long)
    data class Failure(val operation: String, val cause: String? = null, val cleanup: List<String> = emptyList())
    data class Coverage(val failures: List<Failure>) {
        val complete: Boolean get() = failures.isEmpty()
    }

    enum class Membership { ABSENT, PRESENT_NULL, PRESENT_VALUE, UNRESOLVED }
    data class Member(val state: Membership, val witnessed: Boolean = false, val failure: Failure? = null)
    enum class ClaimKind { MISSING, NULL, MALFORMED, NEGATIVE, VALUE, UNREADABLE }
    data class Claim(
        val kind: ClaimKind, val number: Long? = null, val raw: String? = null, val failure: Failure? = null
    )

    data class Property(val name: String, val owner: String, val type: PropertyType,
                        val mandatory: Boolean, val notNull: Boolean)
    data class ClassFact(
        val name: String, val parents: List<String>, val ancestors: List<String>,
        val declared: List<Property>, val effective: List<Property>, val collections: List<Int>,
        val vertex: Boolean, val edge: Boolean, val abstract: Boolean, val application: Boolean, val classId: Claim?
    )
    data class Row(
        val physical: Physical, val concrete: String, val cachedClass: String?, val version: Long,
        val localId: Claim, val members: Map<Request, Member>, val cachedClassFailure: Failure?
    ) {
        val classNameDisagrees: Boolean get() = cachedClassFailure == null && cachedClass != concrete
    }
    // Row identity covers local claims and extents. A pair also needs the concrete class claim.
    data class Evidence(
        val classes: Map<String, ClassFact>, val rows: List<Row>, val extents: Map<String, Coverage>,
        val fields: Map<Request, Coverage>, val classIdentity: Coverage, val rowIdentity: Coverage
    )

    interface Cursor : Iterator<RecordAbstract>, AutoCloseable

    // Read boundary controls let tests fail individual native operations without changing the borrowed transaction.
    open class Reads {
        open fun classes(schema: Schema): Collection<SchemaClass> = schema.classes

        open fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
            val iterator = RecordIteratorCollection<RecordAbstract>(session, collection, true)
            return object : Cursor {
                override fun hasNext() = iterator.hasNext()
                override fun next(): RecordAbstract = iterator.next()
                override fun close() = iterator.close()
            }
        }

        open fun names(row: EntityImpl): List<String> = row.getPropertyNamesInternal(true, false)

        // Use the exact physical entry. Attribute aliases and lazy link loading are not raw values.
        open fun value(row: EntityImpl, name: String): Any? {
            val entry = row.rawEntries.firstOrNull { it.key == name && it.value.exists() }
                ?: throw DatabaseException("Raw entry unavailable after witnessing membership: $name")
            return entry.value.value
        }
    }

    fun read(session: DatabaseSessionEmbedded, requested: Set<Request>): Evidence {
        val tx = session.activeTransaction
        val inventoryFailures = mutableListOf<Failure>()
        val inventory = recover("Schema inventory", inventoryFailures::add) {
            val schema = session.schema
            schema to reads.classes(schema)
        }
        val namedClasses = inventory?.second.orEmpty().mapNotNull { cls ->
            val name = recover("Schema inventory: class name", inventoryFailures::add) { cls.name }
            name?.let { it to cls }
        }.sortedBy { it.first }
        val classes = linkedMapOf<String, ClassFact>()
        for ((name, cls) in namedClasses) {
            val fact = recover("Schema inventory: $name", inventoryFailures::add) { classFact(cls, name) }
            if (fact != null) classes[name] = fact
        }
        val application = classes.filterValues { it.application }
        if (inventory == null || inventoryFailures.isNotEmpty()) {
            val unresolved = Coverage(inventoryFailures.toList())
            return Evidence(classes, emptyList(), application.mapValues { unresolved },
                requested.associateWith { unresolved }, unresolved, unresolved)
        }
        val schema = inventory.first
        val global = mutableListOf<Failure>()
        val extentFailures = application.mapValues { mutableListOf<Failure>() }
        val rows = linkedMapOf<Physical, Row>()
        val inScope = { request: Request, concrete: String ->
            concrete == request.owner || request.owner in classes.getValue(concrete).ancestors
        }

        val collections = linkedMapOf<Int, MutableSet<String>>()
        for (cls in application.values) {
            if (!cls.abstract && cls.collections.isEmpty()) {
                extentFailures.getValue(cls.name) += Failure("No own collection: ${cls.name}")
            }
            for (id in cls.collections) collections.getOrPut(id) { linkedSetOf() } += cls.name
        }
        if (session.effectiveReadAtomicOperation !== tx.atomicOperation) {
            global += Failure("Session reads use a different snapshot")
        }
        if (session.hooks.isNotEmpty()) global += Failure("Session READ hooks can change the observation")
        val scan = if (global.isEmpty()) collections else emptyMap()
        for ((collection, owners) in scan) {
            val failures = mutableListOf<Failure>()
            recover("Collection $collection", failures::add) {
                if (owners.singleOrNull() != schema.getClassByCollectionId(collection)?.name || owners.size != 1) {
                    global += Failure("Uncertain collection owner: $collection")
                }
                reads.open(session, collection).use { cursor ->
                    while (cursor.hasNext()) {
                        val record = cursor.next()
                        val rid = record.identity
                        val physical = Physical(rid.collectionId, rid.collectionPosition)
                        val concrete = schema.getClassByCollectionId(physical.collection)?.name
                        if (physical.collection != collection || concrete == null || concrete !in owners) {
                            global += Failure("Uncertain row attribution: $physical")
                        }
                        if (concrete == null || concrete !in application || !rid.isValidPosition) {
                            global += Failure("Unresolved application witness: $physical")
                            continue
                        }
                        if (physical !in rows) {
                            rows[physical] = row(record, physical, concrete, requested.filter { inScope(it, concrete) })
                        }
                    }
                }
            }
            owners.forEach { extentFailures.getValue(it).addAll(failures) }
        }

        val extents = extentFailures.mapValues { Coverage(global + it.value) }
        val fields = requested.associateWith { request ->
            val failures = if (request.owner in classes) emptyList() else listOf(Failure("Unknown owner: ${request.owner}"))
            Coverage((global + failures + extentFailures.filterKeys { inScope(request, it) }.values.flatten() +
                rows.values.mapNotNull { it.members[request]?.failure }).distinct())
        }
        val classIdentity = Coverage(application.values.mapNotNull { invalid("Class ${it.name}", checkNotNull(it.classId)) })
        val rowIdentity = Coverage((global + extentFailures.values.flatten() +
            rows.values.mapNotNull { invalid("Row ${it.physical}", it.localId) }).distinct())
        val witnesses = rows.values.map { row ->
            row.copy(members = row.members.mapValues { (request, member) ->
                if (member.state == Membership.ABSENT && !fields.getValue(request).complete) Member(Membership.UNRESOLVED)
                else member
            })
        }
        return Evidence(classes, witnesses, extents, fields, classIdentity, rowIdentity)
    }

    private fun classFact(cls: SchemaClass, name: String): ClassFact {
        val ancestors = linkedSetOf<String>()
        fun visit(parent: SchemaClass) {
            if (ancestors.add(parent.name)) parent.superClasses.forEach(::visit)
        }
        val parents = cls.superClasses
        parents.forEach(::visit)
        fun property(p: SchemaProperty) = Property(p.name, p.ownerClass.name, p.type, p.isMandatory, p.isNotNull)
        val application = !cls.isEdgeType && name !in infrastructure
        // An unreadable class ID claim makes class identity coverage incomplete.
        // Extent, field and row identity coverage do not depend on this claim.
        val claim = if (!application) null else claim("Class ID: $name") {
            if (CLASS_ID !in cls.customKeys) Claim(ClaimKind.MISSING)
            else {
                val raw = cls.getCustom(CLASS_ID)
                number(raw, raw?.toIntOrNull()?.toLong())
            }
        }
        return ClassFact(name, parents.map { it.name }, ancestors.toList(),
            cls.declaredProperties.sortedBy { it.name }.map(::property),
            cls.propertiesMap.keys.sorted().map { property(checkNotNull(cls.getProperty(it))) },
            cls.collectionIds.filter { it != SchemaShared.ABSTRACT_COLLECTION_ID },
            cls.isVertexType, cls.isEdgeType, cls.isAbstract, application, claim)
    }

    private fun row(record: RecordAbstract, physical: Physical, concrete: String, requests: List<Request>): Row {
        val entity = record as? EntityImpl
        var problem: Failure? = null
        val keys = if (entity == null) {
            problem = Failure("Application record is not an entity: $physical")
            null
        } else recover("Raw membership: $physical", { problem = it }) { reads.names(entity).toHashSet() }

        val members = requests.associateWith { request ->
            if (keys == null) Member(Membership.UNRESOLVED, failure = problem)
            else if (request.name !in keys) Member(Membership.ABSENT)
            else member(checkNotNull(entity), physical, request.name)
        }
        val local = when {
            keys == null -> Claim(ClaimKind.UNREADABLE, failure = problem)
            LOCAL_ID !in keys -> Claim(ClaimKind.MISSING)
            else -> claim("Local ID: $physical") {
                val raw = reads.value(checkNotNull(entity), LOCAL_ID)
                number(raw, raw as? Long)
            }
        }
        var cachedFailure: Failure? = null
        val cachedName = if (entity == null) null else
            recover("Cached class: $physical", { cachedFailure = it }) { entity.schemaClassName }
        return Row(physical, concrete, cachedName, record.version, local, members, cachedFailure)
    }

    private fun member(entity: EntityImpl, physical: Physical, name: String): Member {
        var problem: Failure? = null
        return recover("Raw value $name: $physical", { problem = it }) {
            val state = if (reads.value(entity, name) == null) Membership.PRESENT_NULL else Membership.PRESENT_VALUE
            Member(state, witnessed = true)
        } ?: Member(Membership.UNRESOLVED, witnessed = true, failure = problem)
    }

    private fun number(raw: Any?, value: Long?): Claim = when {
        raw == null -> Claim(ClaimKind.NULL)
        value == null -> Claim(ClaimKind.MALFORMED, raw = raw as? String ?: raw.javaClass.name)
        value < 0 -> Claim(ClaimKind.NEGATIVE, value, raw as? String)
        else -> Claim(ClaimKind.VALUE, value, raw as? String)
    }

    private fun invalid(label: String, claim: Claim): Failure? =
        if (claim.kind == ClaimKind.VALUE) null else claim.failure ?: Failure("$label: ${claim.kind}")

    private fun claim(label: String, block: () -> Claim): Claim {
        var failure: Failure? = null
        return recover(label, { failure = it }, block) ?: Claim(ClaimKind.UNREADABLE, failure = failure)
    }

    private fun <T> recover(label: String, failed: (Failure) -> Unit, block: () -> T): T? =
        try {
            block()
        } catch (e: RuntimeException) {
            if (Thread.currentThread().isInterrupted || terminalFailure(e)) throw e
            failed(failure(label, e))
            null
        }

    private fun terminalFailure(root: Throwable): Boolean {
        val pending = ArrayDeque<Throwable>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        pending.add(root)
        while (pending.isNotEmpty()) {
            val e = pending.removeLast()
            if (!seen.add(e)) continue
            if (e is Error || e is CancellationException || e is InterruptedException || e is TimeoutException ||
                e is CommandInterruptedException || e is EngineTimeoutException || e is AcquireTimeoutException
            ) return true
            e.cause?.let(pending::add)
            pending.addAll(e.suppressed)
        }
        return false
    }

    private fun failure(label: String, e: Exception) =
        Failure(label, e.toString(), e.suppressed.map { it.toString() })

    private companion object {
        val infrastructure = setOf("O", "V", "E", "OIdentity", "OUser", "ORole",
            "OFunction", "OSchedule", "OSequence", "OSecurityPolicy")
    }
}
