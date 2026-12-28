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
package kotlinx.dnq.util

import jetbrains.exodus.query.metadata.*

internal fun CompleteDeclarationCapture.runtimeInheritedIndexes(type: String): List<InheritedScalarDeclaration> {
    val pins = inheritedScalarIndexes.getValue(type)
    if (pins.isEmpty()) return emptyList()
    return pins.map { InheritedScalarDeclaration(it.databaseName, it.slot.host, it.primitiveTypeName) }
}

internal fun IndexDeclaration.toRuntimeIndex(): IndexImpl = IndexImpl().also { index ->
    index.ownerEntityType = owner
    index.isUnique = unique
    index.fields = fields.map { field ->
        IndexFieldImpl().apply {
            name = field.databaseName
            isProperty = field.isProperty
        }
    }
}

