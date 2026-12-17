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

import jetbrains.exodus.migrate.MigrationFieldKind.*
import jetbrains.shaded.exodus.bindings.ComparableSet
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TypedMigrationMappingsTest {
    @Test
    fun `names are copied and scoped by source type and kind without chaining`() {
        val key = MigrationFieldKey("Item", PROPERTY, "old")
        val names = mutableMapOf(
            key to "renamed",
            key.copy(name = "renamed") to "another",
            key.copy(kind = BLOB) to "payload",
            key.copy(kind = LINK) to "relates",
            key.copy(type = "Other") to "otherProperty"
        )
        val plan = TypedMigrationMappings(names)
        names.clear()
        assertEquals("renamed", plan.destination("Item", PROPERTY, "old"))
        assertEquals("payload", plan.destination("Item", BLOB, "old"))
        assertEquals("relates", plan.destination("Item", LINK, "old"))
        assertEquals("otherProperty", plan.destination("Other", PROPERTY, "old"))
        assertEquals("old", plan.destination("Other", LINK, "old"))
        assertEquals("Old", plan.destination("Item", PROPERTY, "Old"))
    }

    @Test
    fun `only exact scalar strings match the original property and replacements do not chain`() {
        val key = MigrationStringKey("Item", "old", "first")
        val strings = mutableMapOf(key to "second", key.copy(value = "second") to "third",
            key.copy(value = "same") to "same", key.copy(value = "empty") to "", key.copy(value = "1") to "one")
        val plan = TypedMigrationMappings(mapOf(MigrationFieldKey("Item", PROPERTY, "old") to "new"), strings)
        strings.clear()
        assertEquals("new", plan.destination("Item", PROPERTY, "old"))
        assertEquals("second", plan.explicitReplacement("Item", "old", "first"))
        assertEquals("same", plan.explicitReplacement("Item", "old", "same"))
        assertEquals("", plan.explicitReplacement("Item", "old", "empty"))
        assertEquals("one", plan.explicitReplacement("Item", "old", "1"))
        assertNull(plan.explicitReplacement("Item", "old", 1))
        assertNull(plan.explicitReplacement("Item", "new", "first"))
        assertNull(plan.explicitReplacement("Other", "old", "first"))
        val set = ComparableSet<String>().apply { addItem("first") }
        for (unmatched in listOf("First", " first", "firsts", "missing", set, null)) {
            assertNull(plan.explicitReplacement("Item", "old", unmatched))
        }
    }
}
