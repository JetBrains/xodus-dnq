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

/**
 * [candidate] is the strongest representable contribution, not a resolved limit when [unresolved] is true.
 * A null candidate without unresolved evidence means the endpoint is absent.
 */
internal data class ExpectedScalarEndpoint(val candidate: Long? = null, val unresolved: Boolean = false)

internal data class YouTrackDbExpectedScalarLimits(
    val declaration: ScalarDeclaration,
    val lower: ExpectedScalarEndpoint,
    val upper: ExpectedScalarEndpoint
)

/** Reduces inclusive limits on stored values. String lengths count UTF-16 code units after any trimming. */
internal fun ScalarDeclaration.expectedYouTrackDbScalarLimits(): YouTrackDbExpectedScalarLimits {
    val domain = limitDomain()
    var lower = ExpectedScalarEndpoint()
    var upper = ExpectedScalarEndpoint()
    var strongestRawLower: Long? = null
    var strongestRawUpper: Long? = null
    for (constraint in constraints) {
        val builtIn = constraint.implementation == ConstraintImplementation.BUILT_IN && when (constraint.kind) {
            ConstraintKind.NUMERIC_RANGE -> constraint.implementationId == "jetbrains.exodus.entitystore.constraints.inRange"
            ConstraintKind.LENGTH -> constraint.implementationId == "jetbrains.exodus.entitystore.constraints.length"
            ConstraintKind.CUSTOM -> false
        }
        val width = domain?.takeIf { builtIn && it.kind == constraint.kind }?.width
        fun rawEndpoint(number: Long?, length: Int?): Long? = width?.let {
            when (constraint.kind) {
                ConstraintKind.NUMERIC_RANGE -> number.takeIf { length == null }
                ConstraintKind.LENGTH -> length?.toLong().takeIf { number == null }
                ConstraintKind.CUSTOM -> null
            }
        }

        // An out-of-width endpoint can still contradict the opposite limit.
        val rawLower = rawEndpoint(constraint.minValue, constraint.minLength)
        val rawUpper = rawEndpoint(constraint.maxValue, constraint.maxLength)
        if (rawLower != null && (strongestRawLower == null || rawLower > strongestRawLower)) strongestRawLower = rawLower
        if (rawUpper != null && (strongestRawUpper == null || rawUpper < strongestRawUpper)) strongestRawUpper = rawUpper

        fun representable(value: Long?): Long? = value?.takeIf { width != null && it in width }
        val hasLower = constraint.minValue != null || constraint.minLength != null
        val hasUpper = constraint.maxValue != null || constraint.maxLength != null
        // An opaque constraint with no directional evidence cannot establish absence on either side.
        val unknownDirection = constraint.kind == ConstraintKind.CUSTOM || (!builtIn && !hasLower && !hasUpper)
        lower = lower.include(representable(rawLower), hasLower || unknownDirection, ::maxOf)
        upper = upper.include(representable(rawUpper), hasUpper || unknownDirection, ::minOf)
    }
    if (strongestRawLower != null && strongestRawUpper != null && strongestRawLower > strongestRawUpper) {
        lower = lower.copy(unresolved = true)
        upper = upper.copy(unresolved = true)
    }
    return YouTrackDbExpectedScalarLimits(this, lower, upper)
}

private inline fun ExpectedScalarEndpoint.include(
    value: Long?, supplied: Boolean, strongest: (Long, Long) -> Long
): ExpectedScalarEndpoint = if (value == null) {
    if (supplied) copy(unresolved = true) else this
} else {
    copy(candidate = candidate?.let { strongest(it, value) } ?: value)
}

internal fun ScalarDeclaration.supportedYouTrackDbScalarWidth(storage: EngineType): LongRange? =
    limitDomain()?.takeIf { it.storage == storage }?.width

private data class LimitDomain(val storage: EngineType, val width: LongRange) {
    val kind get() = if (storage == EngineType.STRING) ConstraintKind.LENGTH else ConstraintKind.NUMERIC_RANGE
}

private fun ScalarDeclaration.limitDomain(): LimitDomain? {
    if (kind != PropertyType.PRIMITIVE || customType != null || !parameters.isNullOrEmpty()) return null
    // A logical DateTime also maps to LONG, but is not an integral declaration.
    val domain = when (primitiveTypeName?.lowercase()) {
        "byte" -> LimitDomain(EngineType.BYTE, Byte.MIN_VALUE.toLong()..Byte.MAX_VALUE.toLong())
        "short" -> LimitDomain(EngineType.SHORT, Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong())
        "int", "integer" -> LimitDomain(EngineType.INTEGER, Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
        "long" -> LimitDomain(EngineType.LONG, Long.MIN_VALUE..Long.MAX_VALUE)
        "string" -> LimitDomain(EngineType.STRING, 0L..Int.MAX_VALUE.toLong())
        else -> return null
    }
    return domain.takeIf { it.storage == toYouTrackDbProperty().type }
}
