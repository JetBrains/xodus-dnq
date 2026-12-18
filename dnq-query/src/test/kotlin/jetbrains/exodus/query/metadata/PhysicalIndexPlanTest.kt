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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhysicalIndexPlanTest {
    private val title = ModelIndexField(
        IndexFieldDeclaration("db title", true), DeclarationPropertyId("Root", "title"),
        EngineType.STRING, "case-insensitive", optional = true, options = emptyMap()
    )
    private val author = link("author")
    private val editor = link("editor")

    private fun link(name: String) = ModelIndexField(
        IndexFieldDeclaration(name, false), null, EngineType.LINK, null, null, null
    )

    private fun scalar(name: String) = title.copy(field = IndexFieldDeclaration(name, true))

    private fun explicit(vararg fields: ModelIndexField, unique: Boolean = true, position: Int? = null) =
        ExplicitModelIndex(fields.toList(), unique, position)

    private fun plan(vararg indexes: ExplicitModelIndex, owner: String = "Article") =
        planModelIndexes(listOf(ModelIndexType(owner, explicit = indexes.toList())), autoIndex = false)

    @Test
    fun `helper names replace links in place while only the name uses sorted keys`() {
        val linkFirst = plan(explicit(author, title, editor, position = 0))
        val scalarFirst = plan(explicit(title, author, editor, position = 0))
        fun lower(plan: ModelIndexPlan, positions: Map<Int, String>) = lowerPhysicalIndexPlan(plan) { entry ->
            assertSame(plan.coverage.single(), entry)
            positions
        }.single()

        val first = lower(linkFirst, linkedMapOf(2 to "a_editor_key", 0 to "z_author_key"))
        val second = lower(scalarFirst, mapOf(1 to "z_author_key", 2 to "a_editor_key"))
        assertEquals(listOf("z_author_key", "db title", "a_editor_key"), first.keys)
        assertEquals(listOf("db title", "z_author_key", "a_editor_key"), second.keys)
        assertEquals("Article_a_editor_key_db_title_z_author_key_unique", first.name)
        assertEquals("Article_a_editor_key_db_title_z_author_key_unique", second.name)
        assertEquals(listOf(EngineType.LINK, EngineType.STRING, EngineType.LINK), first.backing.fields.map { it.keyType })
        assertSame(linkFirst.required.single(), first.backing)
        assertSame(linkFirst.coverage.single(), first.coverage.single())
        assertEquals(0, first.coverage.single().declaredIndexPosition)
        assertFalse(first.backing.fields.first().resolved)
        assertTrue(first.backing.includesNulls)
    }

    @Test
    fun `legacy deferred names and key iteration stay unchanged`() {
        val legacy = DeferredIndex("Blog Post", linkedSetOf("z", "a b"), unique = true)
        val planned = lowerPhysicalIndexPlan(plan(explicit(scalar("z"), scalar("a b")), owner = "Blog Post")) {
            error("Scalar-only lowering must not ask for helper names")
        }.single()
        assertEquals("Blog_Post_a_b_z_unique", legacy.indexName)
        assertEquals("Blog_Post_a_b_z_unique", planned.name)
        assertEquals(listOf("z", "a b"), legacy.properties.toList())
        assertEquals(listOf("z", "a b"), planned.keys)
    }

    @Test
    fun `coverage attaches to the actual surviving owner without losing explicit pins`() {
        val request = ModelIndexScalar(title, IndexingIntent.FORCE_ON)
        val declared = explicit(title).copy(declaredIndexPosition = 0)
        val types = listOf(
            ModelIndexType("Root", scalars = listOf(request), explicit = listOf(
                declared, declared.copy(declaredIndexPosition = 1)
            )),
            ModelIndexType("Mid", "Root"),
            ModelIndexType("Leaf", "Mid", setOf("Root"), scalars = listOf(request)),
            ModelIndexType("Pinned", "Root", setOf("Root"), explicit = listOf(explicit(title, unique = false)))
        )
        val modeled = planModelIndexes(types, autoIndex = false)
        val (root, pin) = lowerPhysicalIndexPlan(modeled)
        assertEquals(listOf("Root_db_title_unique", "Pinned_db_title"), listOf(root.name, pin.name))
        assertEquals(listOf("db title"), pin.keys)
        assertEquals("Pinned", pin.backing.owner)
        assertSame(title, pin.backing.fields.single())
        assertEquals(
            listOf("Root" to ModelIndexOrigin.EXPLICIT, "Root" to ModelIndexOrigin.EXPLICIT,
                "Root" to ModelIndexOrigin.AUTOMATIC, "Leaf" to ModelIndexOrigin.AUTOMATIC),
            root.coverage.map { it.request.owner to it.origin }
        )
        assertEquals("Pinned" to ModelIndexOrigin.EXPLICIT, pin.coverage.single().let { it.request.owner to it.origin })
        assertEquals(listOf(0, 1, null, null), root.coverage.map { it.declaredIndexPosition })
        assertNull(pin.coverage.single().declaredIndexPosition)
        assertFalse(root.coverage.last().request.unique)
        assertTrue(root.backing.unique)
        assertTrue(root.coverage.all { it.backing === root.backing })
        assertSame(pin.backing, pin.coverage.single().backing)
    }

    @Test
    fun `missing helper names keep unresolved positions and distinct surviving requests`() {
        val mixed = explicit(author, title, editor, position = 0)
        val modeled = plan(mixed, mixed.copy(declaredIndexPosition = 1))
        val (first, second) = lowerPhysicalIndexPlan(modeled) { mapOf(0 to null, 2 to "editor_key") }
        val withoutHelpers = lowerPhysicalIndexPlan(modeled)
        assertEquals(listOf(null, "db title", null), withoutHelpers.first().keys)
        assertEquals(listOf(0, 1), withoutHelpers.map { it.coverage.single().declaredIndexPosition })
        assertEquals(first.backing, second.backing)
        assertNotSame(first.backing, second.backing)
        for ((i, definition) in listOf(first, second).withIndex()) {
            assertEquals(listOf(null, "db title", "editor_key"), definition.keys)
            assertNull(definition.name)
            assertSame(modeled.required[i], definition.backing)
            assertSame(modeled.coverage[i], definition.coverage.single())
            assertEquals(i, definition.coverage.single().declaredIndexPosition)
        }
        assertCollision("Article_author_key_db_title_editor_key_unique") {
            lowerPhysicalIndexPlan(modeled) { mapOf(0 to "author_key", 2 to "editor_key") }
        }
    }

    @Test
    fun `shared backing needs agreement from every original request`() {
        val modeled = plan(explicit(author, title, editor, position = 3))
        val first = modeled.coverage.single()
        // Supply shared coverage directly. Symbolic links do not qualify for planner reuse.
        val second = first.copy(request = first.request.copy(), declaredIndexPosition = 1)
        val shared = modeled.copy(coverage = listOf(first, second))
        val names = mapOf(0 to "author_key", 2 to "editor_key")
        val visited = mutableListOf<Int?>()
        val agreed = lowerPhysicalIndexPlan(shared) {
            visited += it.declaredIndexPosition
            names
        }.single()
        assertEquals(listOf<Int?>(3, 1), visited)
        assertSame(first, agreed.coverage[0])
        assertSame(second, agreed.coverage[1])
        assertEquals(listOf("author_key", "db title", "editor_key"), agreed.keys)
        assertEquals("Article_author_key_db_title_editor_key_unique", agreed.name)

        val unknown = listOf(null, "db title", null)
        for ((left, right, expectedKeys) in listOf(
            Triple(names, null, unknown),
            Triple(null, names, unknown),
            Triple(names, mapOf(0 to null, 2 to "editor_key"), listOf(null, "db title", "editor_key")),
            Triple(names, mapOf(0 to "editor_key", 2 to "author_key"), unknown)
        )) {
            val disputed = lowerPhysicalIndexPlan(shared) { if (it === first) left else right }.single()
            assertNull(disputed.name)
            assertEquals(expectedKeys, disputed.keys)
        }
        assertRejected("physical index key 'db title'") {
            lowerPhysicalIndexPlan(shared) { if (it === first) null else mapOf(0 to "db title", 2 to "editor_key") }
        }
    }

    @Test
    fun `never guess missing declaration positions or realign reordered requests`() {
        val modeled = plan(explicit(title, author, editor, position = 2))
        val addressed = modeled.coverage.single()
        for (unknown in listOf(
            addressed.copy(declaredIndexPosition = null),
            addressed.copy(request = addressed.request.copy(fields = listOf(title, editor, author)))
        )) {
            val lowered = lowerPhysicalIndexPlan(modeled.copy(coverage = listOf(addressed, unknown))) {
                assertSame(addressed, it)
                mapOf(1 to "author_key", 2 to "editor_key")
            }.single()
            assertEquals(listOf("db title", null, null), lowered.keys)
            assertNull(lowered.name)
        }
    }

    @Test
    fun `unresolved scalar facts do not stop name checks or justify reuse`() {
        val unresolved = title.copy(comparison = null)
        val definition = lowerPhysicalIndexPlan(plan(explicit(unresolved))).single()
        assertEquals("Article_db_title_unique", definition.name)
        assertFalse(definition.backing.fields.single().resolved)
        assertNull(definition.backing.fields.single().comparison)
        assertCollision("Article_db_title_unique") {
            lowerPhysicalIndexPlan(plan(explicit(unresolved), explicit(unresolved)))
        }
    }

    @Test
    fun `reject empty and repeated fields and invalid ordered helper input`() {
        assertRejected("Empty index key list") { lowerPhysicalIndexPlan(plan(explicit())) }
        assertRejected("index field ''") { lowerPhysicalIndexPlan(plan(explicit(scalar("")))) }
        assertRejected("index field 'db title'") { lowerPhysicalIndexPlan(plan(explicit(title, title))) }
        assertRejected("index field 'author'") { lowerPhysicalIndexPlan(plan(explicit(author, author))) }
        assertRejected("physical index key ''") {
            lowerPhysicalIndexPlan(plan(explicit(author, position = 0))) { mapOf(0 to "") }
        }
        assertRejected("physical index key 'db title'") {
            lowerPhysicalIndexPlan(plan(explicit(author, title, position = 0))) { mapOf(0 to "db title") }
        }
        assertRejected("physical index key 'helper'") {
            lowerPhysicalIndexPlan(plan(explicit(author, editor, position = 0))) { mapOf(0 to "helper", 1 to "helper") }
        }
        val mixed = plan(explicit(author, title, editor, position = 0))
        assertRejected("Expected 2 ordered link helper keys") {
            lowerPhysicalIndexPlan(mixed) { mapOf(0 to "author_key") }
        }
        assertRejected("Expected 2 ordered link helper keys") {
            lowerPhysicalIndexPlan(mixed) { mapOf(0 to "author_key", 1 to null, 2 to "editor_key") }
        }
        for (misplaced in listOf(1, -1, 3)) {
            assertRejected("Expected link helper key at field position 2") {
                lowerPhysicalIndexPlan(mixed) { mapOf(0 to "author_key", misplaced to null) }
            }
        }
    }

    @Test
    fun `reject reordered and normalized collisions across separate planned backings`() {
        assertCollision("Article_db_title_z_author_key_unique") {
            val modeled = plan(explicit(author, title, position = 0), explicit(title, author, position = 1))
            lowerPhysicalIndexPlan(modeled) { mapOf(it.declaredIndexPosition!! to "z_author_key") }
        }
        assertCollision("Article_db_title_unique") {
            lowerPhysicalIndexPlan(plan(explicit(title), explicit(scalar("db_title"))))
        }
        assertCollision("Article_db_title_unique") {
            lowerPhysicalIndexPlan(plan(explicit(title), explicit(scalar("db title_unique"), unique = false)))
        }
        val a = ModelIndexType("Article", explicit = listOf(explicit(scalar("part_key"))))
        val b = ModelIndexType("Article_part", explicit = listOf(explicit(scalar("key"))))
        assertCollision("Article_part_key_unique") {
            lowerPhysicalIndexPlan(planModelIndexes(listOf(a, b), autoIndex = false))
        }
    }

    @Test
    fun `keep independent case peers and still reject exact collisions`() {
        val lower = explicit(scalar("db"))
        val upper = explicit(scalar("DB"))
        val modeled = plan(lower, upper)
        val definitions = lowerPhysicalIndexPlan(modeled)
        assertEquals(listOf("Article_db_unique", "Article_DB_unique"), definitions.map { it.name })
        assertEquals(listOf(listOf("db"), listOf("DB")), definitions.map { it.keys })
        assertCollision("Article_DB_unique") {
            lowerPhysicalIndexPlan(modeled, separatelyManagedNames = listOf("Article_DB_unique"))
        }
        assertCollision("Article_DB_unique") {
            lowerPhysicalIndexPlan(plan(lower, upper, explicit(scalar("DB_unique"), unique = false)))
        }
    }

    @Test
    fun `check exact managed names even when another name is unresolved`() {
        val modeled = plan(explicit(author), explicit(title))
        assertCollision("Article_db_title_unique") {
            lowerPhysicalIndexPlan(modeled, separatelyManagedNames = listOf("Article_db_title_unique"))
        }
        val definitions = lowerPhysicalIndexPlan(
            modeled, separatelyManagedNames = listOf("Article_identity", "Article_DB_Title_unique")
        )
        assertEquals(listOf(null, "Article_db_title_unique"), definitions.map { it.name })
    }

    private fun assertCollision(name: String, action: () -> Unit) {
        assertTrue(assertRejected("Planned index '$name'", action).contains("conflicts with"))
    }

    private fun assertRejected(reason: String, action: () -> Unit): String {
        val message = assertFailsWith<IllegalArgumentException>(block = action).message.orEmpty()
        assertTrue(message.contains(reason), "Expected '$reason', got $message")
        return message
    }
}
