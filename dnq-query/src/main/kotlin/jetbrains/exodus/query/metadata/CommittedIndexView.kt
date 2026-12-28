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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded

/** Capture before reading evidence. Pending schema DDL need not stage a record or index write. */
internal class CommittedIndexView(session: DatabaseSessionEmbedded) {
    private val tx = session.activeTransaction
    private val version = tx.mutationVersion

    init {
        requireCurrent(session)
    }

    fun requireCurrent(session: DatabaseSessionEmbedded) {
        check(session.activeTransactionOrNull === tx && tx.mutationVersion == version &&
            session.txSchemaState == null && tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty() &&
            session.hooks.isEmpty() && session.effectiveReadAtomicOperation === tx.atomicOperation
        ) { "Index evidence requires the same unmodified committed view without hooks" }
    }
}
