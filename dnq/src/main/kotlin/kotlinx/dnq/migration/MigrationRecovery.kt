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

import jetbrains.exodus.database.exceptions.UniqueIndexViolationException

/**
 * What the DISK launcher knows when startup fails. Not a durable journal or permission to replay
 * scripts: the committed history is authoritative on the next launch. Fix the cause before retrying.
 */
enum class MigrationRecovery(val guidance: String) {
    PREPARATION_FAILED("Check the target, model and history. Earlier class and sequence preparation may remain."),
    FRESH_INCOMPLETE("No baseline was committed. Do not adopt this partial database; initialize an absent target."),
    MIGRATION_ROLLED_BACK("The migration writer rolled back. Retry after correction; prepared classes and reserved IDs may remain."),
    COMMIT_UNCERTAIN("Reopen with the same release and catalog. Let committed history decide; do not replay scripts manually."),
    CLEANUP_PENDING("Migration committed. Resume declaration and class cleanup with the same migration policy."),
    INDEXES_UNCONFIRMED("Migration committed. Retry with migration authority to recover the unconfirmed index batch."),
    INDEX_REPAIR_REQUIRED("Resolve the reported index conflict before migration. Do not clear the build marker manually."),
    RUNTIME_INITIALIZATION_FAILED("Migration is complete. Correct runtime initialization and reopen with the same catalog."),
}

/** An exception from commit is not a confirmed rollback, even if subsequent cleanup succeeds. */
internal enum class WriteOutcome { UNKNOWN, ROLLED_BACK, COMMITTED }

internal fun DiskMigrationTarget.recoveryAfter(failure: Throwable): MigrationRecovery = when (recovery) {
    MigrationRecovery.PREPARATION_FAILED -> if (failure is IndexRecoveryRefused)
        MigrationRecovery.INDEX_REPAIR_REQUIRED else recovery
    MigrationRecovery.COMMIT_UNCERTAIN -> when (writeOutcome) {
        WriteOutcome.UNKNOWN -> recovery
        WriteOutcome.ROLLED_BACK -> if (exclusivelyCreated) MigrationRecovery.FRESH_INCOMPLETE else MigrationRecovery.MIGRATION_ROLLED_BACK
        WriteOutcome.COMMITTED -> if (exclusivelyCreated) MigrationRecovery.RUNTIME_INITIALIZATION_FAILED else MigrationRecovery.CLEANUP_PENDING
    }
    MigrationRecovery.INDEXES_UNCONFIRMED -> if (failure is UniqueIndexViolationException || failure is IndexRecoveryRefused)
        MigrationRecovery.INDEX_REPAIR_REQUIRED else recovery
    else -> recovery
}
