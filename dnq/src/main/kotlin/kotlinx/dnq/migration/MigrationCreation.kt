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

import com.jetbrains.teamsys.dnq.database.ConstraintsUtil.isEmptyPrimitiveProperty
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.youTrackDbEngineSchemaClasses
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.rawValue
import kotlinx.dnq.util.RelationshipOperations
import kotlinx.dnq.util.RelationshipScope

/** Per-writer allocation. A pending RID does not imply a temporary application identity. */
internal class MigrationCreation(
    private val session: DatabaseSessionEmbedded,
    private val scope: RelationshipScope,
    private val operations: RelationshipOperations,
    private val retirement: MigrationRetirement?,
) {
    private class TemporaryClass {
        var next = 0L
        val fields = sortedMapOf<String, Pair<String, PropertyType>>(String.CASE_INSENSITIVE_ORDER)
    }

    private val temporary = mutableMapOf<String, TemporaryClass>()
    private val allocators = mutableMapOf<String, DBSequence>()

    fun isTemporary(name: String) = name in temporary

    fun ownsTemporaryRow(row: VertexEntityImpl): Boolean =
        row.schemaClassName in temporary && operations.isCreated(row)

    fun create(name: String): VertexEntityImpl {
        val type = scope.declaredTypes[name]
        val nextId = if (type != null) {
            require(!type.isAbstract && type.registrationCategory == NATURAL) { "Cannot create non-concrete entity $name" }
            val counter = allocators.getOrPut(name) {
                val cls = checkNotNull(session.schema.getClass(name)) { "Missing modeled class $name" }
                check(cls.name == name && cls.isVertexType && !cls.isAbstract) { "Invalid creation target $name" }
                val sequenceName = localEntityIdSequenceName(name)
                val sequence = checkNotNull(session.metadata.sequenceLibrary.getSequence(sequenceName)) {
                    "Missing local ID sequence for $name"
                }
                check(sequence.sequenceType == DBSequence.SEQUENCE_TYPE.ORDERED && sequence.getName(session) == sequenceName) {
                    "Invalid local ID sequence for $name"
                }
                sequence
            }
            // Exactly the allocator used by ordinary DNQ writes. An aborted attempt can leave gaps.
            counter.next(session)
        } else {
            val local = temporary.getOrPut(name) {
                require(className.matches(name) && !name.equals(ScalarMigrationScripts.HISTORY_CLASS, true) &&
                    youTrackDbEngineSchemaClasses.none { it.equals(name, true) } && session.schema.getClass(name) == null &&
                    scope.declaredTypes.keys.none { it.equals(name, true) }) { "Invalid or occupied intermediate class $name" }
                operations.createTemporaryClass(name)
                TemporaryClass()
            }
            local.next++
        }
        check(nextId >= 0) { "Local identity exhausted for $name" }
        val row = session.newVertex(name) as VertexEntityImpl
        row.setProperty(LOCAL_ID, nextId, PropertyType.LONG)
        operations.registerCreated(row)
        return row
    }

    /** Standalone intermediate fields are raw values. Bind a stored name to one type across all scripts and rows. */
    fun temporaryDestination(owner: String, field: String, type: PropertyType): Boolean {
        val local = temporary[owner] ?: return false
        val binding = local.fields.getOrPut(field) { field to type }
        require(binding.first == field && binding.second == type) { "Conflicting intermediate field $owner.$field" }
        return true
    }

    fun checkCreated(requiredFields: Map<String, Set<String>>) {
        operations.forEachCreated { row ->
            val type = checkNotNull(row.schemaClassName)
            for (name in requiredFields[type].orEmpty()) {
                check(!isEmptyPrimitiveProperty(row.rawValue(name))) { "Required scalar $type.$name missing or empty at ${row.identity}" }
            }
        }
    }

    private fun discardTemporary(row: VertexEntityImpl) {
        val type = checkNotNull(row.schemaClassName)
        for (peer in row.getVertices(Direction.BOTH)) {
            val other = checkNotNull(peer.schemaClassName)
            check(other in temporary || retirement?.willPurge(other) == true) {
                "Temporary $type still linked to surviving $other; disconnect it before completing the migration"
            }
        }
        row.delete()
    }

    /** No new session or durable allocator per temporary type. Drop dependents before their endpoints. */
    fun finish() {
        if (temporary.isEmpty()) return
        operations.forEachCreated { row ->
            if (row.schemaClassName in temporary) discardTemporary(row)
        }
        for (label in operations.temporaryEdgeLabels) session.schema.dropClass(label)
        for (name in temporary.keys) session.schema.dropClass(name)
    }

    private companion object {
        val className = Regex("[A-Za-z][A-Za-z0-9_]*")
    }
}
