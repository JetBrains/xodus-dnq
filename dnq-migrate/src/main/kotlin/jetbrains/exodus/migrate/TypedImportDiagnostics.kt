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

import kotlinx.dnq.migration.FreshImportFailed
import kotlinx.dnq.migration.ImportPreflightRejected
import kotlinx.dnq.migration.FreshImportReport
import java.util.IdentityHashMap

private class DiagnosticInspectionFailure(part: String) :
    IllegalStateException("Cannot inspect Xodus import $part")

/** Never retain foreign exceptions, paths, source values or their messages in typed diagnostics. */
internal fun safeTypedImportFailure(error: Throwable): Throwable {
    val seen = IdentityHashMap<Throwable, Boolean>()
    var remaining = 32
    var interrupted = Thread.currentThread().isInterrupted
    var truncated = false

    fun causeOf(failure: Throwable): Throwable? = try {
        failure.cause
    } catch (inspection: Throwable) {
        interrupted = interrupted || inspection.isMigrationInterruption() || Thread.currentThread().isInterrupted
        DiagnosticInspectionFailure("failure cause")
    }

    fun suppressedOf(failure: Throwable): Array<Throwable> = try {
        failure.suppressed
    } catch (inspection: Throwable) {
        interrupted = interrupted || inspection.isMigrationInterruption() || Thread.currentThread().isInterrupted
        arrayOf(DiagnosticInspectionFailure("suppressed failures"))
    }

    fun project(failure: Throwable): Throwable {
        interrupted = interrupted || failure.isMigrationInterruption() || Thread.currentThread().isInterrupted
        if (remaining <= 0 || seen.put(failure, true) != null) {
            truncated = true
            return IllegalStateException("Xodus import diagnostic limit reached")
        }
        remaining--
        val safe = when (failure) {
            is MigrationReleaseFailure -> IllegalStateException("Xodus import ${failure.kind} failed")
            is StrictBlobFailure -> failure.site.failure(failure.problem, failure.bytesRead)
            is ImportMappingFailure, is DiagnosticInspectionFailure -> IllegalStateException(failure.message)
            else -> IllegalStateException("Xodus import failure: ${failure.javaClass.name}")
        }
        causeOf(failure)?.let { safe.initCause(project(it)) }
        for (secondary in suppressedOf(failure)) {
            if (remaining <= 0) { truncated = true; break }
            safe.addSuppressed(project(secondary))
        }
        return safe
    }

    fun addSafeSuppressed(safe: Throwable, original: Throwable) {
        for (secondary in suppressedOf(original)) {
            if (remaining <= 0) { truncated = true; break }
            safe.addSuppressed(project(secondary))
        }
    }

    return try {
        val safe = when (error) {
            is FreshImportFailed -> error.withSafeCause(project(causeOf(error) ?: error)).also {
                addSafeSuppressed(it, error)
            }
            is ImportPreflightRejected -> ImportPreflightRejected(error.report).also {
                addSafeSuppressed(it, error)
            }
            is XodusImportReleaseException ->
                XodusImportReleaseException(error.report, project(causeOf(error) ?: error)).also {
                    addSafeSuppressed(it, error)
                }
            else -> project(error)
        }
        if (truncated) safe.addSuppressed(IllegalStateException("Xodus import diagnostic limit reached"))
        safe
    } finally {
        if (interrupted || Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
    }
}

internal inline fun <T> typedImportBoundary(work: () -> T): T = try {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Xodus import interrupted")
    val result = work()
    if (Thread.currentThread().isInterrupted) {
        val interrupted = InterruptedException("Xodus import interrupted after source release")
        if (result is FreshImportReport && result.baselineCommitted) throw XodusImportReleaseException(result, interrupted)
        throw interrupted
    }
    result
} catch (failure: Throwable) {
    throw safeTypedImportFailure(failure)
}
