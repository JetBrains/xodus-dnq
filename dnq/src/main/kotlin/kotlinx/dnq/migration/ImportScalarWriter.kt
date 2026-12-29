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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.PropertyType as ModelPropertyType
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity

/** Values are admitted against the captured physical plan, never against a first observed row. */
internal class ImportScalarWriter(private val plan: MigrationSchemaPlan, private val options: FreshImportOptions) {
    private data class Field(val type: PropertyType, val element: PropertyType?, val text: Boolean)

    private val fields: Map<String, Map<String, Field>> = plan.scalars.mapValues { (_, cls) ->
        cls.lookups.mapValues { (_, lookup) ->
            val declaration = checkNotNull(lookup.selected?.limits?.declaration)
            val native = checkNotNull(lookup.type)
            val element = if (native == PropertyType.EMBEDDEDSET)
                checkNotNull(NativeNonPrimitiveScalarTarget.from(declaration)?.linkedType) else null
            Field(native, element, declaration.kind == ModelPropertyType.TEXT)
        }
    }

    private fun field(type: String, name: String): Field? = fields[type]?.get(name)

    private fun payloadField(type: String, name: String): Field? =
        field(type, name)?.takeIf { it.type == PropertyType.LINK }

    private fun reserved(type: String, name: String): Boolean =
        isImportReservedPropertyName(name) || plan.generated.effective[type]?.containsKey(name) == true ||
            name.startsWith("out_", ignoreCase = true) || name.startsWith("in_", ignoreCase = true)

    private fun issue(findings: ImportFindings, reason: String, row: ImportRow, name: String) =
        findings.add(reason, name, row.id)

    private fun inspectValue(
        row: ImportRow, name: String, value: Any, target: Field?,
        findings: ImportFindings, warnings: ImportFindings?, converted: MutableMap<String, Any>?,
    ) {
        if (target == null) {
            issue(findings, if (reserved(row.id.type, name)) "reserved scalar destination" else "unknown scalar destination", row, name)
            return
        }
        if (target.type == PropertyType.LINK) {
            issue(findings, "ordinary value on payload destination", row, name)
            return
        }
        try {
            val result = convert(value, target, warn = warnings != null) {
                issue(checkNotNull(warnings), "lossy native scalar conversion", row, name)
            }
            converted?.put(name, result)
        } catch (failure: IllegalArgumentException) {
            issue(findings, if (failure.message == "Converted set members collide") "converted set member collision"
                else "incompatible scalar value", row, name)
        }
    }

    /** Payload suppliers are not opened by preflight. */
    fun inspect(row: ImportRow, blockers: ImportFindings, warnings: ImportFindings) =
        validate(row, blockers, warnings, null)

    private fun validate(
        row: ImportRow, blockers: ImportFindings, warnings: ImportFindings?,
        converted: MutableMap<String, Any>?,
    ) {
        val known = row.id.type in fields
        if (!known) {
            issue(blockers, "unknown entity type", row, row.id.type)
            return
        }
        for (name in plan.requiredFields[row.id.type].orEmpty()) {
            val value = row.values[name]
            if ((value == null || value == "") && name !in row.payloads) {
                issue(blockers, "missing required scalar", row, name)
            }
        }
        for ((name, value) in row.values) {
            if (name in row.payloads) {
                if (payloadField(row.id.type, name) == null) issue(blockers, "scalar/payload collision", row, name)
                // The original blob wins only on an actual payload destination.
            } else if (field(row.id.type, name) == null && !reserved(row.id.type, name) &&
                name !in row.appliedProperties && options.skipObsoleteData) {
                if (warnings != null) issue(warnings, "omitted obsolete scalar", row, name)
            } else inspectValue(row, name, value, field(row.id.type, name), blockers, warnings, converted)
        }
        for ((name, _) in row.payloads) {
            if (payloadField(row.id.type, name) == null) {
                val reason = if (field(row.id.type, name) != null || reserved(row.id.type, name))
                    "payload on non-payload destination" else "unknown payload destination"
                if (reason == "unknown payload destination" && name !in row.appliedPayloads && options.skipObsoleteData) {
                    if (warnings != null) issue(warnings, "omitted obsolete payload", row, name)
                } else issue(blockers, reason, row, name)
            }
        }
    }

    private fun accepted(value: Any, type: PropertyType): Any = when (type) {
        PropertyType.BOOLEAN -> value.takeIf { it is Boolean }
        PropertyType.STRING -> (value as? String)?.let(::replacingMalformedUtf8)
        PropertyType.BYTE -> value.takeIf { it is Byte }
        PropertyType.SHORT -> when (value) { is Byte -> value.toShort(); is Short -> value; else -> null }
        PropertyType.INTEGER -> when (value) { is Byte -> value.toInt(); is Short -> value.toInt(); is Int -> value; else -> null }
        PropertyType.LONG -> when (value) { is Byte -> value.toLong(); is Short -> value.toLong(); is Int -> value.toLong(); is Long -> value; else -> null }
        PropertyType.FLOAT -> when (value) { is Byte -> value.toFloat(); is Short -> value.toFloat(); is Int -> value.toFloat(); is Float -> value; else -> null }
        PropertyType.DOUBLE -> when (value) {
            is Byte -> value.toDouble(); is Short -> value.toDouble(); is Int -> value.toDouble()
            is Long -> value.toDouble(); is Float -> value.toString().toDouble(); is Double -> value
            else -> null
        }
        else -> null
    } ?: throw IllegalArgumentException("Incompatible value for $type")

    private fun lossy(source: Any, stored: Any): Boolean = when {
        source is String -> source != stored
        source is Byte || source is Short || source is Int || source is Long ->
            when (stored) {
                is Float -> integralLoss((source as Number).toLong(), stored.toDouble())
                is Double -> integralLoss((source as Number).toLong(), stored)
                else -> false
            }
        source is Float && stored is Double -> java.lang.Float.compare(stored.toFloat(), source) != 0
        else -> false
    }

    // toLong saturates at MAX_VALUE; 2^63 could otherwise look equal to Long.MAX_VALUE.
    private fun integralLoss(source: Long, stored: Double): Boolean =
        stored >= -Long.MIN_VALUE.toDouble() || stored.toLong() != source

    private inline fun convert(value: Any, target: Field, warn: Boolean, loss: () -> Unit): Any {
        if (target.type == PropertyType.EMBEDDEDSET) {
            val source = value as? Set<*> ?: throw IllegalArgumentException("Not a source set")
            val result = LinkedHashSet<Any>(source.size)
            for (member in source) {
                val actual = accepted(member ?: throw IllegalArgumentException("Null set member"), checkNotNull(target.element))
                if (warn && lossy(member, actual)) loss()
                if (!result.add(actual)) throw IllegalArgumentException("Converted set members collide")
            }
            return result
        }
        val actual = accepted(value, target.type)
        if (warn && lossy(value, actual)) loss()
        return actual
    }

    private fun prepared(row: ImportRow, warnings: ImportFindings?): Map<String, Any> {
        val blockers = ImportFindings()
        val converted = LinkedHashMap<String, Any>(row.values.size)
        validate(row, blockers, warnings, converted)
        check(blockers.isEmpty) { "Invalid import scalars at ${row.id}: ${blockers.snapshot()}" }
        return converted
    }

    private val payloads = ImportPayloads(options.allowSourceBlobOpenFailure, plan.requiredFields)

    fun write(
        session: DatabaseSessionEmbedded, vertex: Vertex, row: ImportRow, warnings: ImportFindings, batch: ImportValueCounts,
    ) {
        val properties = prepared(row, warnings)
        for ((name, value) in properties) {
            val destination = checkNotNull(field(row.id.type, name))
            if (destination.type == PropertyType.EMBEDDEDSET) {
                @Suppress("UNCHECKED_CAST")
                vertex.newEmbeddedSet(name, value as MutableSet<Any>)
            } else {
                // Admissibility is ours; the typed native setter performs the compatible widening.
                vertex.setProperty(name, if (value is Number) row.values.getValue(name) else value, destination.type)
            }
        }
        batch.properties += properties.size
        for ((name, source) in row.payloads) {
            val field = payloadField(row.id.type, name) ?: continue
            val data = payloads.read(source, row.id, name)
            if (data == null) {
                warnings.add("source blob open skipped during copy", name, row.id)
                batch.skipped++
                continue
            }
            val hash = if (field.text) payloads.textHash(data, row.id, name) else null
            vertex.setProperty(name, session.newBlob(data))
            vertex.setProperty(YTDBVertexEntity.blobSizeProperty(name), data.size.toLong(), PropertyType.LONG)
            if (hash != null) vertex.setProperty(YTDBVertexEntity.blobHashProperty(name), hash, PropertyType.INTEGER)
            batch.blobs++
        }
    }

    fun compareFields(vertex: VertexEntityImpl, row: ImportRow) {
        for ((name, expected) in prepared(row, null)) {
            val type = checkNotNull(field(row.id.type, name)).type
            check(vertex.checkPropertyAccess(name) &&
                vertex.getPropertyTypeInternal(name)?.publicPropertyType == type &&
                vertex.getProperty<Any>(name) == expected) { "Scalar mismatch at ${row.id}.$name" }
        }
    }

    fun compareBlobs(row: ImportRow, warnings: ImportFindings, checked: ImportValueCounts, load: () -> VertexEntityImpl) {
        var vertex: VertexEntityImpl? = null
        for ((name, source) in row.payloads) {
            val field = payloadField(row.id.type, name) ?: continue
            val input = payloads.open(source, row.id, name)
            if (input == null) {
                warnings.add("source blob open skipped during verification", name, row.id)
                checked.skipped++
                continue
            }
            input.use {
                val target = vertex ?: load().also { loaded -> vertex = loaded }
                payloads.verify(it, source.size, row.id, name, field.text, target)
            }
            checkImportActive()
            checked.blobs++
        }
    }
}

/** Keep an already well-formed String intact; only malformed UTF-16 needs the legacy round trip. */
private fun replacingMalformedUtf8(value: String): String {
    var i = 0
    while (i < value.length) {
        val char = value[i++]
        if (char.isHighSurrogate() && i < value.length && value[i].isLowSurrogate()) i++
        else if (char.isSurrogate()) return String(value.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
    }
    return value
}
