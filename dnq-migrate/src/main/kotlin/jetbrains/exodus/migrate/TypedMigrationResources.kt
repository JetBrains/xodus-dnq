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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.StoreTransaction
import jetbrains.shaded.exodus.env.Environment
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException

internal open class MigrationDestinationRefusal(message: String) : IllegalArgumentException(message)

private class PlannedDestinationRefusal(message: String) : MigrationDestinationRefusal(message)

internal fun requireMigrationDestination(valid: Boolean, message: () -> String) {
    if (!valid) throw PlannedDestinationRefusal(message())
}

private class TypedCopyCheck(message: String) : IllegalStateException(message)

internal fun checkTypedCopy(valid: Boolean, message: String) {
    if (!valid) throw TypedCopyCheck(message)
}

// These envelopes carry provenance and owned release failures without mutating foreign errors.
internal enum class TypedReleaseKind(val label: String) {
    BATCH_ABORT("batch abort"), SOURCE_ABORT("source abort"), DDL_ROLLBACK("DDL rollback"),
    FRESHNESS_ROLLBACK("freshness rollback"), POOLED_CLOSE("pooled session close"),
    TARGET_CLOSE("target store close"), SEQUENCE_CURSOR_CLOSE("sequence cursor close"),
    BLOB_CURSOR_CLOSE("blob metadata cursor close"), SEQUENCE_ROLLBACK("sequence rollback"),
    SEQUENCE_RECOVERY("sequence cache recovery"), SEQUENCE_CLOSE("sequence side session close"),
    VERIFICATION_ABORT("verification abort"), VERIFICATION_ROWS_CLOSE("verification result close"),
    SOURCE_STORE_CLOSE("source store close"), SOURCE_ENVIRONMENT_CLOSE("source environment close")
}

private class OwnedTypedRelease(val kind: TypedReleaseKind, val failure: Throwable) :
    RuntimeException(null, null, false, false)

private class TypedReleaseFailure(val primary: Throwable, val release: OwnedTypedRelease) :
    RuntimeException(null, null, false, false)

private class TypedBlobDiagnostic(val failure: StrictBlobFailure, val metadataOnly: Boolean) :
    RuntimeException(null, null, false, false)

private class TypedFreshnessDiagnostic(val failure: XodusMigrationFreshnessRefusal) :
    RuntimeException(null, null, false, false)

private class ForeignTypedFailure(val failure: Throwable) : RuntimeException(null, null, false, false)

private class TypedSessionWorkFailure(val primary: Throwable) : RuntimeException(null, null, true, false)

private class TypedLaunchFailure(val diagnostic: Throwable) : RuntimeException(null, null, false, false)

// Only the public copy and check delegates supply already-projected failures.
internal fun <R> typedLaunchStep(phase: String, projected: Boolean = false, work: () -> R): R = try {
    requireTypedCopyUninterrupted()
    work().also { requireTypedCopyUninterrupted() }
} catch (failure: Throwable) {
    val safe = if (projected && failure !is InterruptedException) failure else safeTypedMigrationFailure(failure)
    throw TypedLaunchFailure(IllegalStateException("Typed migration $phase failed", safe))
}

internal fun <R> withTypedLaunchSource(
    openEnvironment: () -> Environment,
    openStore: (Environment) -> PersistentEntityStore,
    work: (PersistentEntityStore) -> R
): R {
    var environment: Environment? = null
    var store: PersistentEntityStore? = null
    return withTypedRelease({ environment?.close() }, TypedReleaseKind.SOURCE_ENVIRONMENT_CLOSE) {
        val env = typedLaunchStep("source environment open") { openEnvironment().also { environment = it } }
        withTypedRelease({ store?.close() }, TypedReleaseKind.SOURCE_STORE_CLOSE) {
            val source = typedLaunchStep("source store open") { openStore(env).also { store = it } }
            work(source)
        }
    }
}

internal fun <R> YTDBDatabaseProvider.withTypedTargetSession(work: (DatabaseSessionEmbedded) -> R): R {
    val thread = Thread.currentThread()
    var interrupted = thread.isInterrupted
    requireTypedCopyUninterrupted()
    var completed = false
    val result = try {
        withSession { session ->
            try {
                requireTypedCopyUninterrupted()
                work(session).also { completed = true }
            } catch (failure: Throwable) {
                // The provider closes the pooled session after the callback. Give that close
                // a suppression-enabled carrier even when the callback throws a foreign primary.
                throw TypedSessionWorkFailure(failure)
            } finally {
                interrupted = interrupted || thread.isInterrupted
            }
        }
    } catch (failure: Throwable) {
        if (completed) throw OwnedTypedRelease(TypedReleaseKind.POOLED_CLOSE, failure)
        throw failure
    } finally {
        if (interrupted) thread.interrupt()
    }
    requireTypedCopyUninterrupted()
    return result
}

internal fun <R> withForeignTypedFailure(work: () -> R): R = try {
    work()
} catch (failure: Throwable) {
    throw ForeignTypedFailure(failure)
}

internal fun <R> withTypedBlobDiagnostic(metadataOnly: Boolean = false, work: () -> R): R = try {
    work()
} catch (failure: StrictBlobFailure) {
    throw TypedBlobDiagnostic(failure, metadataOnly)
}

internal fun withTypedFreshnessDiagnostic(work: () -> Unit) = try {
    work()
} catch (failure: XodusMigrationFreshnessRefusal) {
    throw TypedFreshnessDiagnostic(failure)
}

internal fun requireTypedCopyUninterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Typed migration interrupted")
}

internal fun <R> withTypedRelease(
    release: () -> Unit, kind: TypedReleaseKind = TypedReleaseKind.BATCH_ABORT, work: () -> R
): R {
    val result = runCatching {
        requireTypedCopyUninterrupted()
        work()
    }
    finishTypedRelease(result.exceptionOrNull(), kind, release)
    val value = result.getOrThrow()
    requireTypedCopyUninterrupted()
    return value
}

// Cleanup runs even when interrupted. A reported interruption stays set through later cleanup.
internal fun finishTypedRelease(primary: Throwable?, kind: TypedReleaseKind, release: () -> Unit) {
    val thread = Thread.currentThread()
    var interrupted = thread.isInterrupted || primary?.isTypedInterruption() == true
    try {
        release()
    } catch (secondary: Throwable) {
        interrupted = interrupted || secondary.isTypedInterruption()
        val failure = OwnedTypedRelease(kind, secondary)
        throw if (primary == null) failure else TypedReleaseFailure(primary, failure)
    } finally {
        if (interrupted) thread.interrupt()
    }
}

private fun Throwable.isTypedInterruption(): Boolean =
    this is InterruptedException || this is ClosedByInterruptException ||
        (this is InterruptedIOException && this !is SocketTimeoutException)

internal fun <R> PersistentEntityStore.withTypedSourceRead(read: (StoreTransaction) -> R): R {
    val caller = currentTransaction
    var owned: StoreTransaction? = null
    return withTypedRelease({
        (owned ?: currentTransaction)?.takeUnless { it === caller || it.isFinished }?.abort()
    }, TypedReleaseKind.SOURCE_ABORT) {
        read(beginReadonlyTransaction().also { owned = it })
    }
}

internal fun <R> YTDBDatabaseProvider.withTypedVerificationTarget(read: (DatabaseSessionEmbedded) -> R): R {
    val graph = graph as YTDBGraphEmbedded
    graph.requireIdleMigrationGraph()
    requireTypedCopyUninterrupted()
    // Lease directly from the supplied graph's pool. Native thread activation is per session.
    val session = graph.acquireSession()
    return withTypedRelease(session::close, TypedReleaseKind.POOLED_CLOSE) {
        checkTypedCopy(session.activeTransactionOrNull == null, "Verification lease is not idle")
        val owned = FrontendTransactionImpl(session, true)
        withTypedRelease({
            if (session.activeTransactionOrNull === owned) session.rollback()
        }, TypedReleaseKind.VERIFICATION_ABORT) {
            session.begin(owned)
            checkTypedCopy(session.activeTransactionOrNull === owned, "Verification activation differs")
            requireTypedCopyUninterrupted()
            read(session)
        }
    }
}

/** Project diagnostics without retaining foreign throwable objects, messages or identities. */
internal fun safeTypedMigrationFailure(error: Throwable): Throwable {
    var budget = 32
    var truncated = false
    val thread = Thread.currentThread()
    var interrupted = thread.isInterrupted
    fun observe(current: Throwable) {
        interrupted = interrupted || thread.isInterrupted || current.isTypedInterruption()
    }

    fun project(current: Throwable, foreign: Boolean = false, releaseKind: TypedReleaseKind? = null): Throwable {
        val releases = ArrayDeque<OwnedTypedRelease>()
        var primary = current
        while (!foreign) {
            primary = when (val envelope = primary) {
                is TypedReleaseFailure -> {
                    releases.addFirst(envelope.release)
                    envelope.primary
                }
                is TypedSessionWorkFailure -> {
                    for (failure in envelope.suppressed.reversed()) {
                        releases.addFirst(OwnedTypedRelease(TypedReleaseKind.POOLED_CLOSE, failure))
                    }
                    envelope.primary
                }
                else -> break
            }
        }
        if (!foreign && primary is TypedLaunchFailure) {
            return primary.diagnostic.apply { releases.forEach { addSuppressed(project(it)) } }
        }
        if (!foreign && primary is OwnedTypedRelease) {
            return project(primary.failure, foreign = true, releaseKind = primary.kind).apply {
                releases.forEach { addSuppressed(project(it)) }
            }
        }
        val untrusted = foreign || primary is ForeignTypedFailure
        if (!foreign && primary is ForeignTypedFailure) primary = primary.failure
        val blobDiagnostic = if (untrusted) null else primary as? TypedBlobDiagnostic
        val freshness = !untrusted && primary is TypedFreshnessDiagnostic
        if (primary is TypedBlobDiagnostic && !untrusted) primary = primary.failure
        if (primary is TypedFreshnessDiagnostic && freshness) primary = primary.failure

        observe(primary)
        fun nested(error: Throwable): Throwable? {
            observe(error)
            if (budget <= 0) {
                truncated = true
                return null
            }
            budget--
            return project(error, untrusted)
        }
        // Strict copy owns the direct CLOSE on its safe primary. Its summary is not nested detail.
        val (streamCloses, otherSuppressed) = primary.suppressed.partition {
            blobDiagnostic?.metadataOnly == false && it is StrictBlobFailure && it.problem == BlobProblem.CLOSE
        }
        val suppressed = otherSuppressed.mapNotNull { nested(it) }
        val cause = try {
            primary.cause?.let { nested(it) }
        } catch (inspection: Throwable) {
            observe(inspection)
            IllegalStateException("Cannot inspect migration failure cause")
        }
        val safe = when {
            blobDiagnostic != null -> {
                val blob = blobDiagnostic.failure
                if (blobDiagnostic.metadataOnly) {
                    BlobSite(BlobPhase.METADATA, BlobSide.SOURCE, BlobIdentity("<unknown>", "<entries>"))
                        .failure(BlobProblem.METADATA)
                } else blob.site.failure(blob.problem)
            }
            freshness -> XodusMigrationFreshnessRefusal("Target freshness inspection refused", cause)
            !untrusted && primary is PlannedDestinationRefusal ->
                MigrationDestinationRefusal(primary.message.orEmpty().safeMetadata())
            !untrusted && primary is TypedCopyCheck -> IllegalStateException(primary.message)
            releaseKind != null ->
                IllegalStateException("Typed migration ${releaseKind.label} failed: ${primary.javaClass.name}")
            primary is InterruptedException -> IllegalStateException("Typed migration interrupted")
            else -> IllegalStateException("Typed migration failure: ${primary.javaClass.name}")
        }
        if (cause != null && !freshness) safe.initCause(cause)
        streamCloses.forEach {
            val close = it as StrictBlobFailure
            safe.addSuppressed(close.site.failure(close.problem))
        }
        releases.forEach { safe.addSuppressed(project(it)) }
        suppressed.forEach(safe::addSuppressed)
        return safe
    }
    return try {
        project(error).apply {
            if (truncated) addSuppressed(IllegalStateException("Migration diagnostic limit reached"))
        }
    } finally {
        if (interrupted || thread.isInterrupted) thread.interrupt()
    }
}

private fun String.safeMetadata() = replace(Regex("""[\p{Cc}\p{Zl}\p{Zp}]"""), "?")
