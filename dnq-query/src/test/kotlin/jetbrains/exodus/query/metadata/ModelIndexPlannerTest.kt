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

import jetbrains.exodus.query.metadata.IndexingIntent.DEFAULT
import jetbrains.exodus.query.metadata.IndexingIntent.FORCE_OFF
import jetbrains.exodus.query.metadata.IndexingIntent.FORCE_ON
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType

class ModelIndexPlannerTest {
    private val title = ModelIndexField(
        IndexFieldDeclaration("db_title", true), DeclarationPropertyId("Root", "title"),
        EngineType.STRING, "case-insensitive", optional = true, options = emptyMap()
    )
    private val link = ModelIndexField(
        IndexFieldDeclaration("author", false), DeclarationPropertyId("Root", "author"),
        EngineType.LINK, "default", optional = false, options = emptyMap()
    )

    private fun scalar(field: ModelIndexField, intent: IndexingIntent? = DEFAULT) =
        ModelIndexScalar(field, intent)

    private fun index(owner: String, vararg fields: ModelIndexField, unique: Boolean = false) =
        ModelIndexDefinition(owner, fields.toList(), unique)

    private fun explicit(request: ModelIndexDefinition, backing: ModelIndexDefinition) =
        ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, request, backing)

    private fun automatic(request: ModelIndexDefinition, backing: ModelIndexDefinition) =
        ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, request, backing)

    private fun assertPlan(
        plan: ModelIndexPlan,
        definitions: List<ModelIndexDefinition>,
        coverage: List<ModelIndexCoverage>,
        context: String = ""
    ) {
        assertEquals(definitions, plan.required, context)
        assertEquals(coverage, plan.coverage, context)
        for (definition in plan.required) assertTrue(definition.includesNulls, context)
        for (entry in plan.coverage) {
            assertTrue(plan.required.any { it === entry.backing }, "No surviving backing for $entry $context")
        }
    }

    @Test
    fun `ordinary and Boolean policy for omission null true and false with either global setting`() {
        fun check(type: EngineType, global: Boolean, expected: Boolean, scalar: ModelIndexScalar) {
            val input = ModelIndexType("Root", scalars = listOf(scalar))
            val definition = index("Root", scalar.field)
            assertPlan(
                planModelIndexes(listOf(input), global),
                if (expected) listOf(definition) else emptyList(),
                if (expected) listOf(automatic(definition, definition)) else emptyList(),
                "$type global=$global intent=${scalar.intent}"
            )
        }

        val flag = ModelIndexField(
            IndexFieldDeclaration("enabled", true), DeclarationPropertyId("Root", "enabled"),
            EngineType.BOOLEAN, "default", optional = false, options = emptyMap()
        )
        for (global in listOf(false, true)) {
            check(EngineType.STRING, global, global, scalar(title))
            check(EngineType.STRING, global, global, scalar(title, IndexingIntent.fromIndexed(null)))
            check(EngineType.STRING, global, true, scalar(title, IndexingIntent.fromIndexed(true)))
            check(EngineType.STRING, global, false, scalar(title, IndexingIntent.fromIndexed(false)))
            check(EngineType.BOOLEAN, global, false, scalar(flag))
            check(EngineType.BOOLEAN, global, false, scalar(flag, IndexingIntent.fromIndexed(null)))
            check(EngineType.BOOLEAN, global, true, scalar(flag, IndexingIntent.fromIndexed(true)))
            check(EngineType.BOOLEAN, global, false, scalar(flag, IndexingIntent.fromIndexed(false)))
        }
    }

    @Test
    fun `unknown exact intent fails even when global indexing is off or a backing exists`() {
        val child = ModelIndexType(
            "Child", "Root", setOf("Root"), scalars = listOf(scalar(title, null)),
            explicit = listOf(ExplicitModelIndex(listOf(title), unique = true))
        )
        for (global in listOf(false, true)) {
            val failure = assertFailsWith<IllegalArgumentException> {
                planModelIndexes(listOf(ModelIndexType("Root"), child), global)
            }
            assertTrue(failure.message.orEmpty().contains("Child.db_title"))
        }
    }

    @Test
    fun `force off leaves independent unique and mixed explicit indexes in declaration order`() {
        val input = ModelIndexType(
            "Root", scalars = listOf(scalar(title, FORCE_OFF)),
            explicit = listOf(
                ExplicitModelIndex(listOf(link, title), unique = true),
                ExplicitModelIndex(listOf(title, link), unique = true),
                ExplicitModelIndex(listOf(title), unique = true)
            )
        )
        val linkFirst = index("Root", link, title, unique = true)
        val scalarFirst = index("Root", title, link, unique = true)
        val unique = index("Root", title, unique = true)
        for (global in listOf(false, true)) {
            assertPlan(
                planModelIndexes(listOf(input), global),
                listOf(linkFirst, scalarFirst, unique),
                listOf(explicit(linkFirst, linkFirst), explicit(scalarFirst, scalarFirst), explicit(unique, unique))
            )
        }
    }

    @Test
    fun `declared positions survive parent first ordering and shared backings`() {
        val rating = title.copy(
            field = IndexFieldDeclaration("rating", true), declaration = DeclarationPropertyId("Root", "rating")
        )
        val parent = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(rating), true, 0)))
        val child = ModelIndexType(
            "Child", "Root", setOf("Root"), scalars = listOf(scalar(title, FORCE_ON)),
            explicit = listOf(
                ExplicitModelIndex(listOf(title), true),
                ExplicitModelIndex(listOf(title, rating), true, 0),
                ExplicitModelIndex(listOf(title, rating), true, 1)
            )
        )
        val parentIndex = index("Root", rating, unique = true)
        val generated = index("Child", title, unique = true)
        val composite = index("Child", title, rating, unique = true)
        val plan = planModelIndexes(listOf(child, parent), false)
        assertPlan(plan, listOf(parentIndex, generated, composite), listOf(
            ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, parentIndex, parentIndex, 0),
            explicit(generated, generated),
            ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, composite, composite, 0),
            ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, composite, composite, 1),
            automatic(index("Child", title), generated)
        ))
        assertSame(plan.coverage[2].backing, plan.coverage[3].backing)
    }

    @Test
    fun `automatic requests without ancestor reuse proof still match local definitions`() {
        val root = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(title), true)))
        val child = ModelIndexType("Child", "Root", setOf("Root"),
            scalars = listOf(ModelIndexScalar(title, FORCE_ON, allowAncestorReuse = false)))
        val rootIndex = index("Root", title, unique = true)
        val request = index("Child", title)
        assertPlan(planModelIndexes(listOf(root, child), false), listOf(rootIndex, request),
            listOf(explicit(rootIndex, rootIndex), automatic(request, request)))

        val local = index("Child", title, unique = true)
        val withLocal = child.copy(explicit = listOf(ExplicitModelIndex(listOf(title), true)))
        assertPlan(planModelIndexes(listOf(root, withLocal), false), listOf(rootIndex, local),
            listOf(explicit(rootIndex, rootIndex), explicit(local, local), automatic(request, local)))
    }

    @Test
    fun `a mixed composite prefix covers neither a local nor an inherited scalar`() {
        val root = ModelIndexType(
            "Root", scalars = listOf(scalar(title)),
            explicit = listOf(ExplicitModelIndex(listOf(title, link), unique = true))
        )
        val child = ModelIndexType("Child", "Root", setOf("Root"), listOf(scalar(title)))
        val composite = index("Root", title, link, unique = true)
        val local = index("Root", title)
        val inherited = index("Child", title)
        assertPlan(
            planModelIndexes(listOf(root, child), true),
            listOf(composite, local),
            listOf(explicit(composite, composite), automatic(local, local), automatic(inherited, local))
        )
        assertPlan(
            planModelIndexes(listOf(root.copy(scalars = emptyList()), child), true),
            listOf(composite, inherited),
            listOf(explicit(composite, composite), automatic(inherited, inherited))
        )
    }

    @Test
    fun `deep requests use the surviving unique definition even when intermediates disappear`() {
        val root = ModelIndexType(
            "Root", scalars = listOf(scalar(title.copy(), FORCE_ON)),
            explicit = listOf(ExplicitModelIndex(listOf(title), unique = true))
        )
        val a = ModelIndexType("A", "Root", setOf("Root"), listOf(scalar(title.copy(), FORCE_ON)))
        val b = ModelIndexType("B", "A", setOf("A", "Root"), listOf(scalar(title, FORCE_ON)))
        val c = ModelIndexType("C", "B", setOf("A", "B", "Root"), listOf(scalar(title, FORCE_ON)))
        val d = ModelIndexType("D", "C", setOf("C", "Root"), listOf(scalar(title, FORCE_ON)))
        val inputs = listOf(d, c, b, a, root)
        val unique = index("Root", title, unique = true)
        val plan = planModelIndexes(inputs, false)
        assertPlan(
            plan, listOf(unique),
            listOf(
                explicit(unique, unique),
                automatic(index("Root", title), unique),
                automatic(index("A", title), unique),
                automatic(index("B", title), unique),
                automatic(index("C", title), unique),
                automatic(index("D", title), unique)
            )
        )
        assertEquals(plan, planModelIndexes(inputs, false))
        assertEquals(plan, planModelIndexes(inputs.reversed(), false))
    }

    @Test
    fun `each scalar selects independently across classes with no intermediate request`() {
        val count = ModelIndexField(
            IndexFieldDeclaration("count", true), DeclarationPropertyId("Leaf", "count"),
            EngineType.INTEGER, "default", optional = false, options = emptyMap()
        )
        val root = ModelIndexType("Root", scalars = listOf(scalar(title)))
        val middle = ModelIndexType("Middle", "Root", scalars = listOf(scalar(title, FORCE_OFF)))
        val leaf = ModelIndexType(
            "Leaf", "Middle", setOf("Root"),
            listOf(scalar(count), scalar(title, FORCE_ON))
        )
        val inherited = index("Root", title)
        val local = index("Leaf", count)
        assertPlan(
            planModelIndexes(listOf(leaf, middle, root), true),
            listOf(inherited, local),
            listOf(
                automatic(inherited, inherited), automatic(local, local),
                automatic(index("Leaf", title), inherited)
            )
        )
    }

    @Test
    fun `wide leaves probe ancestors only for inherited requests`() {
        for (size in listOf(16, 32)) {
            val root = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(title), unique = true)))
            val rootIndex = index("Root", title, unique = true)
            val chain = (1 until size).fold(listOf(root)) { types, i ->
                types + ModelIndexType("Middle$i", types.last().name)
            }
            val scope = CountingOwnerScope(chain.map { it.name }.toSet())
            val required = mutableListOf(rootIndex)
            val coverage = mutableListOf(explicit(rootIndex, rootIndex))
            val leaves = (0 until size).map { leaf ->
                val owner = "Leaf${leaf.toString().padStart(2, '0')}"
                val localFields = (0 until size).map { slot ->
                    val name = "slot$slot"
                    title.copy(field = IndexFieldDeclaration(name, true), declaration = DeclarationPropertyId(owner, name))
                }
                val unique = index(owner, localFields[0], unique = true)
                val nonunique = index(owner, localFields[1])
                required += listOf(unique, nonunique)
                coverage += listOf(explicit(unique, unique), explicit(nonunique, nonunique))
                localFields.forEachIndexed { slot, field ->
                    val request = index(owner, field)
                    val backing = when (slot) {
                        0 -> unique
                        1 -> nonunique
                        else -> request.also { required += it }
                    }
                    coverage += automatic(request, backing)
                }
                coverage += automatic(index(owner, title), rootIndex)
                ModelIndexType(
                    owner, chain.last().name, scope,
                    localFields.map { scalar(it) } + scalar(title, FORCE_ON),
                    listOf(ExplicitModelIndex(unique.fields, unique = true), ExplicitModelIndex(nonunique.fields, unique = false))
                )
            }

            val plan = planModelIndexes(leaves.reversed() + chain.reversed(), autoIndex = true)
            assertEquals(size * size, scope.probes, "Only the inherited request on each leaf walks the chain")
            assertPlan(plan, required, coverage, "size=$size")
        }
    }

    // The planner checks scope membership once per ancestor visited.
    private class CountingOwnerScope(private val owners: Set<String>) : AbstractSet<String>() {
        var probes = 0
            private set
        override val size get() = owners.size
        override fun iterator() = owners.iterator()
        override fun contains(element: String): Boolean {
            probes++
            return element in owners
        }
    }

    @Test
    fun `a removed intermediate cannot lend its coverage proof to a descendant`() {
        val root = ModelIndexType("Root", scalars = listOf(scalar(title)))
        val a = ModelIndexType("A", "Root", setOf("Root"), listOf(scalar(title)))
        val b = ModelIndexType("B", "A", setOf("A"), listOf(scalar(title)))
        val c = ModelIndexType("C", "B", setOf("B"), listOf(scalar(title)))
        val rootIndex = index("Root", title)
        val bIndex = index("B", title)
        assertPlan(
            planModelIndexes(listOf(c, b, a, root), true),
            listOf(rootIndex, bIndex),
            listOf(
                automatic(rootIndex, rootIndex),
                automatic(index("A", title), rootIndex),
                automatic(bIndex, bIndex),
                automatic(index("C", title), bIndex)
            )
        )
    }

    @Test
    fun `ancestor coverage is specific to each sibling and a sibling is not an ancestor`() {
        val root = ModelIndexType("Root", scalars = listOf(scalar(title)))
        val a = ModelIndexType("A", "Root", scalars = listOf(scalar(title)))
        val b = ModelIndexType("B", "Root", setOf("A"), listOf(scalar(title)))
        val c = ModelIndexType("C", "Root", setOf("Root"), listOf(scalar(title)))
        val local = index("Root", title)
        val first = index("A", title)
        val second = index("B", title)
        assertPlan(
            planModelIndexes(listOf(a, c, b, root), true),
            listOf(local, first, second),
            listOf(
                automatic(local, local), automatic(first, first), automatic(second, second),
                automatic(index("C", title), local)
            )
        )
    }

    @Test
    fun `child uniqueness stays local even with equivalent ancestor coverage`() {
        val root = ModelIndexType("Root", scalars = listOf(scalar(title)))
        val child = ModelIndexType(
            "Child", "Root", setOf("Root"), listOf(scalar(title)),
            listOf(ExplicitModelIndex(listOf(title), unique = true))
        )
        val sibling = ModelIndexType("Sibling", "Root", setOf("Root"), listOf(scalar(title)))
        val parent = index("Root", title)
        val unique = index("Child", title, unique = true)
        assertPlan(
            planModelIndexes(listOf(root, child, sibling), true),
            listOf(parent, unique),
            listOf(
                automatic(parent, parent), explicit(unique, unique),
                automatic(index("Child", title), unique), automatic(index("Sibling", title), parent)
            )
        )
    }

    @Test
    fun `a nonunique child pin survives ancestor uniqueness and shares a definition without losing either origin`() {
        val root = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(title), true)))
        val child = ModelIndexType(
            "Child", "Root", setOf("Root"), listOf(scalar(title, FORCE_ON)),
            listOf(ExplicitModelIndex(listOf(title), false))
        )
        val unique = index("Root", title, unique = true)
        val pin = index("Child", title)
        assertPlan(
            planModelIndexes(listOf(child, root), false),
            listOf(unique, pin),
            listOf(explicit(unique, unique), explicit(pin, pin), automatic(pin, pin))
        )
        assertPlan(
            planModelIndexes(listOf(child.copy(scalars = listOf(scalar(title, FORCE_OFF))), root), true),
            listOf(unique, pin),
            listOf(explicit(unique, unique), explicit(pin, pin))
        )
    }

    @Test
    fun `matching explicit declarations stay local to each owner`() {
        for (unique in listOf(false, true)) {
            val root = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(title), unique)))
            val child = ModelIndexType(
                "Child", "Root", setOf("Root"), explicit = listOf(ExplicitModelIndex(listOf(title.copy()), unique))
            )
            val parent = index("Root", title, unique = unique)
            val local = index("Child", title, unique = unique)
            assertPlan(
                planModelIndexes(listOf(child, root), false),
                listOf(parent, local),
                listOf(explicit(parent, parent), explicit(local, local))
            )
        }
    }

    @Test
    fun `equal unresolved local pins and automatic requests each keep their own backing`() {
        for (unknown in listOf(title.copy(comparison = null), title.copy(options = null))) {
            val child = ModelIndexType(
                "Child", "Root", scalars = listOf(scalar(unknown.copy(), FORCE_ON)),
                explicit = listOf(ExplicitModelIndex(listOf(unknown), unique = false))
            )
            val pin = index("Child", unknown)
            val local = index("Child", unknown.copy())
            val plan = planModelIndexes(listOf(ModelIndexType("Root"), child), false)
            assertPlan(
                plan, listOf(pin, local),
                listOf(explicit(pin, pin), automatic(local, local)),
                unknown.toString()
            )
            assertNotSame(plan.required[0], plan.required[1])
            assertSame(plan.required[0], plan.coverage[0].backing)
            assertSame(plan.required[1], plan.coverage[1].backing)
            for (entry in plan.coverage) assertSame(entry.request, entry.backing)
        }
    }

    @Test
    fun `one mismatching field fact prevents both local unique and ancestor substitution`() {
        val variants = listOf(
            title.copy(declaration = DeclarationPropertyId("Child", "title")),
            title.copy(declaration = DeclarationPropertyId("Root", "other")),
            title.copy(field = IndexFieldDeclaration("other", true)),
            title.copy(field = IndexFieldDeclaration("db_title", false)),
            title.copy(keyType = EngineType.LONG),
            title.copy(comparison = "binary"),
            title.copy(optional = false),
            title.copy(options = mapOf("direction" to "descending"))
        )
        for (variant in variants) assertNoSubstitution(variant, title)
    }

    @Test
    fun `two unknowns never prove field equivalence`() {
        for (unknown in listOf(
            title.copy(declaration = null), title.copy(comparison = null),
            title.copy(optional = null), title.copy(options = null)
        )) assertNoSubstitution(unknown, unknown)
    }

    private fun assertNoSubstitution(candidate: ModelIndexField, requested: ModelIndexField) {
        val ancestor = ModelIndexType("Root", explicit = listOf(ExplicitModelIndex(listOf(candidate), false)))
        val child = ModelIndexType(
            "Child", "Root", setOf("Root"), listOf(scalar(requested, FORCE_ON)),
            listOf(ExplicitModelIndex(listOf(candidate), true))
        )
        val inherited = index("Root", candidate)
        val unique = index("Child", candidate, unique = true)
        val local = index("Child", requested)
        assertPlan(
            planModelIndexes(listOf(child, ancestor), false),
            listOf(inherited, unique, local),
            listOf(explicit(inherited, inherited), explicit(unique, unique), automatic(local, local)),
            candidate.toString()
        )
    }

    @Test
    fun `ambiguous or cyclic ownership cannot establish a hierarchy`() {
        val a = ModelIndexType("A", "B")
        assertFailsWith<IllegalArgumentException> { planModelIndexes(listOf(a, a), false) }
        assertFailsWith<IllegalArgumentException> { planModelIndexes(listOf(a, ModelIndexType("B", "A")), false) }
    }
}
