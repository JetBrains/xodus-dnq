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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class YouTrackDbExpectedScalarLimitsTest {
    @Test
    fun `reduces repeated bounds within one declaration and retains the original evidence`() {
        val scalar = scalar("Long", range(-9, 40), range(-4, 70), range(-6, 12), range(-4, 12))
        check(scalar, -4, 12)
        check(scalar.copy(constraints = scalar.constraints.reversed()), -4, 12)
        val redeclared = scalar.copy(property = DeclarationPropertyId("Child", "value"), constraints = listOf(range(5)))
        check(redeclared, 5, null)
        check(scalar, -4, 12)
    }

    @Test
    fun `distinguishes omitted endpoints from both captured DSL defaults`() {
        check(scalar("Long"), null, null)
        check(scalar("Long", range()), null, null)
        check(scalar("Long", range(-5)), -5, null)
        check(scalar("Long", range(max = 9)), null, 9)
        // min(-5) leaves the upper default. max(9) leaves the signed lower limit at zero.
        check(scalar("Long", range(-5, Long.MAX_VALUE)), -5, Long.MAX_VALUE)
        check(scalar("Integer", range(-5, Long.MAX_VALUE)), -5, null, upperUnresolved = true)
        check(scalar("Integer", range(0, 9)), 0, 9)
    }

    @Test
    fun `uses the exact width of each supported integral type`() {
        check(scalar("byte", range(-128, 127)), -128, 127)
        check(scalar("Short", range(-32768, 32767)), -32768, 32767)
        check(scalar("int", range(-2147483648, 2147483647)), -2147483648, 2147483647)
        check(scalar("Integer", range(-1, -1)), -1, -1)
        check(scalar("long", range(Long.MIN_VALUE, Long.MAX_VALUE)), Long.MIN_VALUE, Long.MAX_VALUE)
        check(scalar("Byte", range(-129, 10)), null, 10, lowerUnresolved = true)
        check(scalar("Short", range(-7, 32768)), -7, null, upperUnresolved = true)
        check(scalar("int", range(-2147483649, 2147483648)), null, null, true, true)
    }

    @Test
    fun `keeps valid contributions without resolving a side that also has an invalid bound`() {
        check(scalar("Byte", range(-129, 8), range(-6, 4)), -6, 4, lowerUnresolved = true)
        check(scalar("Byte", range(-6, 128), range(-3, 4)), -3, 4, upperUnresolved = true)
    }

    @Test
    fun `leaves inverted limits unresolved within and across restrictions`() {
        check(scalar("Integer", range(8, 3)), 8, 3, true, true)
        check(scalar("Integer", range(8), range(max = 3)), 8, 3, true, true)
    }

    @Test
    fun `detects integral inversion even when an endpoint exceeds storage width`() {
        check(scalar("Byte", range(128, 4)), null, 4, true, true)
        check(scalar("Byte", range(-6, 4), range(max = -129)), -6, 4, true, true)
    }

    @Test
    fun `requires a matching logical type and storage mapping`() {
        for (type in listOf("DateTime", "Float", "Double", "String", "Unknown", null)) {
            check(scalar(type, range(-3)), null, null, lowerUnresolved = true)
        }
        val value = scalar("Long", range(-3, 7))
        check(value.copy(kind = PropertyType.BLOB), null, null, true, true)
        check(value.copy(customType = CustomTypeDeclaration("Example", "Binding")), null, null, true, true)
        check(value.copy(primitiveTypeName = "Set", parameters = listOf("Long")), null, null, true, true)
        check(value.copy(parameters = listOf("Long")), null, null, true, true)
        check(value.copy(parameters = emptyList()), -3, 7)
    }

    @Test
    fun `requires exact built in descriptors and retains ambiguity on the affected side`() {
        val subclass = range(-3).copy(implementation = ConstraintImplementation.SUBCLASS)
        check(scalar("Long", subclass, range(max = 7)), null, 7, lowerUnresolved = true)
        val wrongId = range(max = 7).copy(implementationId = "Example")
        check(scalar("Long", range(-3), wrongId), -3, null, upperUnresolved = true)
        val mixed = range(-3, 7).copy(maxLength = 9)
        check(scalar("Long", mixed), -3, null, upperUnresolved = true)
        check(scalar("Long", mixed.copy(maxValue = -4)), -3, null, upperUnresolved = true)
        check(scalar("Long", subclass.copy(minValue = 8), range(max = 7)), null, 7, lowerUnresolved = true)
        val custom = ConstraintDeclaration(ConstraintKind.CUSTOM, "Example", ConstraintImplementation.CUSTOM)
        check(scalar("Long", range(-3, 7), custom), -3, 7, true, true)
    }

    @Test
    fun `reduces UTF-16 length limits only on directly stored strings`() {
        val defaults = length(0, Int.MAX_VALUE)
        check(scalar("String", defaults), 0, Int.MAX_VALUE.toLong())
        val value = scalar("String", defaults, length(2, 8), length(max = 4))
        check(value, 2, 4)
        check(value.copy(kind = PropertyType.TEXT), null, null, true, true)
        check(scalar("String", length(-1, 4)), null, 4, lowerUnresolved = true)
        check(scalar("String", length(2)), 2, null)
        check(scalar("Long", length(max = 4)), null, null, upperUnresolved = true)
    }

    @Test
    fun `detects string length inversion even when an endpoint is negative`() {
        check(scalar("String", length(2, -1)), 2, null, true, true)
        check(scalar("String", length(2, 8), length(max = -1)), 2, 8, true, true)
    }

    private fun check(
        scalar: ScalarDeclaration, lower: Long?, upper: Long?,
        lowerUnresolved: Boolean = false, upperUnresolved: Boolean = false
    ) {
        val result = scalar.expectedYouTrackDbScalarLimits()
        assertSame(scalar, result.declaration)
        assertEquals(ExpectedScalarEndpoint(lower, lowerUnresolved), result.lower)
        assertEquals(ExpectedScalarEndpoint(upper, upperUnresolved), result.upper)
    }

    private fun scalar(type: String?, vararg constraints: ConstraintDeclaration) = ScalarDeclaration(
        DeclarationPropertyId("Source", "value"), "storedName", PropertyType.PRIMITIVE, type, null,
        IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL, constraints.toList()
    )

    private fun range(min: Long? = null, max: Long? = null) = ConstraintDeclaration(
        ConstraintKind.NUMERIC_RANGE, "jetbrains.exodus.entitystore.constraints.inRange",
        ConstraintImplementation.BUILT_IN, minValue = min, maxValue = max
    )

    private fun length(min: Int? = null, max: Int? = null) = ConstraintDeclaration(
        ConstraintKind.LENGTH, "jetbrains.exodus.entitystore.constraints.length",
        ConstraintImplementation.BUILT_IN, minLength = min, maxLength = max
    )
}
