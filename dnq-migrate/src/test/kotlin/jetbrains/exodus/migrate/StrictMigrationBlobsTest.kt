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

import jetbrains.shaded.exodus.entitystore.QueryCancellingPolicy
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlin.test.*

class StrictMigrationBlobsTest {
    private val source = BlobIdentity("1-2", "original")
    private val target = BlobIdentity("4-5", "renamed")

    @Test
    fun `copy consumes one open once and treats empty and unknown lengths as present`() {
        for ((payload, length) in listOf(byteArrayOf(1, 2, 3) to 3L, byteArrayOf() to 0L, byteArrayOf(4) to null)) {
            val stream = Probe(payload)
            var opens = 0
            var writes = 0
            val blob = StrictSourceBlob(source, length, open = { opens++; stream })
            assertEquals(BlobCopy.Copied(payload.size.toLong()), copyStrictBlob(blob, target) {
                writes++
                assertEquals(0, stream.consumed)
                assertEquals(0, stream.eof)
                val actual = if (payload.isEmpty()) it.readAllBytes()
                else byteArrayOf(it.read().toByte()) + it.readAllBytes()
                assertContentEquals(payload, actual)
                it.close() // The helper still owns the source delegate.
                assertEquals(0, stream.closes)
            })
            assertEquals(1, opens)
            assertEquals(1, writes)
            assertEquals(payload.size, stream.consumed)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `only ordinary source open failures can skip and do no further copy work`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        for (open in listOf<() -> InputStream?>({ null }, { throw secret() }, { throw SocketTimeoutException() })) {
            var opens = 0
            val blob = StrictSourceBlob(source, 12, open = { opens++; open() })
            val denied = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(blob, target) { fail("unexpected write") }
            }
            assertEquals(1, opens)
            assertEquals(site, denied.site)
            assertEquals(BlobProblem.OPEN, denied.problem)
            assertSafe(denied)
            assertEquals(BlobCopy.Skipped(site), copyStrictBlob(blob, target, true) { fail("unexpected write") })
            assertEquals(2, opens)
        }
    }

    @Test
    fun `source open cannot skip interruption fatal runtime failure or failed cause inspection`() {
        val uninspectable = object : IOException("private-payload") {
            override val cause: Throwable get() = throw AssertionError("private-payload-cause")
        }
        for ((error, interrupted) in listOf(
            IOException(InterruptedException()) to true, IOException(AssertionError()) to false,
            IllegalStateException() to false, java.util.concurrent.CancellationException() to false,
            uninspectable to false
        )) {
            try {
                val blob = StrictSourceBlob(source, null, { throw error })
                val failure = assertFailsWith<StrictBlobFailure> { blob.acquire(BlobPhase.VERIFY, true) }
                assertEquals(BlobProblem.OPEN, failure.problem)
                assertEquals(interrupted, Thread.currentThread().isInterrupted)
                assertSafe(failure)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `interruption raised by source open cause inspection remains fatal`() {
        val failingGetters = listOf<() -> Nothing>(
            { Thread.currentThread().interrupt(); throw secret() },
            { throw InterruptedIOException("private-payload-cause") }
        )
        for (allowSkip in listOf(false, true)) for (getCause in failingGetters) {
            var opens = 0
            val error = object : IOException("private-payload") {
                override val cause: Throwable get() = getCause()
            }
            val blob = StrictSourceBlob(source, 0, { opens++; throw error })
            val failure = interruptedAt(BlobProblem.OPEN) {
                copyStrictBlob(blob, target, allowSkip) { fail("unexpected write") }
            }
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(1, opens)
        }
    }

    @Test
    fun `copy stops on short overlong early and skip paths without draining leftovers`() {
        for ((length, consume) in listOf(2L to -1, 0L to -1, 1L to 1, null to 0, null to 2)) {
            val stream = Probe(byteArrayOf(7))
            val blob = StrictSourceBlob(source, length, { stream })
            val failure = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(blob, target, true) {
                    when (consume) {
                        -1 -> it.readAllBytes()
                        1 -> assertEquals(7, it.read())
                        2 -> it.skip(1)
                    }
                }
            }
            assertEquals(if (consume == 2) BlobProblem.READ else BlobProblem.LENGTH, failure.problem)
            assertEquals(BlobSide.SOURCE, failure.site.side)
            assertEquals(if (consume == -1 || consume == 1) 1 else 0, stream.consumed)
            assertEquals(if (consume == -1) 1 else 0, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `read write and close errors retain only safe sites including suppressed close`() {
        for (problem in listOf(BlobProblem.READ, BlobProblem.WRITE, BlobProblem.CLOSE)) {
            val stream = Probe(byteArrayOf(7), brokenRead = problem == BlobProblem.READ, brokenClose = true)
            val failure = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(StrictSourceBlob(source, 1, { stream }), target, true) {
                    if (problem == BlobProblem.WRITE) throw unsafeFailure()
                    it.readAllBytes()
                }
            }
            assertEquals(problem, failure.problem)
            val side = if (problem == BlobProblem.WRITE) BlobSide.TARGET else BlobSide.SOURCE
            assertEquals(BlobSite(BlobPhase.COPY, side, if (side == BlobSide.TARGET) target else source), failure.site)
            if (problem != BlobProblem.CLOSE) {
                val release = assertIs<StrictBlobFailure>(failure.suppressed.single())
                assertEquals(BlobProblem.CLOSE, release.problem)
                assertEquals(source, release.site.identity)
            } else assertTrue(failure.suppressed.isEmpty())
            assertSafe(failure)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only cancellation does not open or write`() {
        val policy = object : QueryCancellingPolicy {
            override fun needToCancel() = true
            override fun doCancel() = Thread.currentThread().interrupt()
        }
        for (allowSkip in listOf(false, true)) {
            var opens = 0
            var writes = 0
            val blob = StrictSourceBlob(source, 0, { opens++; Probe(byteArrayOf()) }, {
                QueryCancellingPolicy.cancelIfNecessary(policy)
            })
            interruptedAt(BlobProblem.OPEN) { copyStrictBlob(blob, target, allowSkip) { writes++; it.read() } }
            assertEquals(0, opens)
            assertEquals(0, writes)
        }
    }

    @Test
    fun `interrupted opener closes its stream without calling the writer`() {
        for (allowSkip in listOf(false, true)) {
            var opens = 0
            var writes = 0
            val stream = Probe(byteArrayOf(), brokenClose = true)
            val blob = StrictSourceBlob(source, 0, { opens++; stream.also { Thread.currentThread().interrupt() } })
            val failure = interruptedAt(BlobProblem.OPEN) {
                copyStrictBlob(blob, target, allowSkip) { writes++; it.read() }
            }
            assertCloseAttachment(failure)
            assertEquals(1, opens)
            assertEquals(0, writes)
            assertEquals(0, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only read failure hides the result even if the writer catches it`() {
        for (allowSkip in listOf(false, true)) for (payload in listOf(byteArrayOf(), byteArrayOf(42))) {
            var reads = 0
            var first: Throwable? = null
            val stream = Probe(payload, onRead = { reads++; Thread.currentThread().interrupt() })
            interruptedAt(BlobProblem.READ) {
                copyStrictBlob(StrictSourceBlob(source, payload.size.toLong(), { stream }), target, allowSkip) {
                    first = runCatching { if (payload.isEmpty()) it.read(ByteArray(1)) else it.read() }.exceptionOrNull()
                    Thread.interrupted()
                    runCatching { it.read() }
                }
            }
            assertEquals(BlobProblem.READ, assertIs<StrictBlobFailure>(first).problem)
            assertEquals(1, reads)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `caught source read failure blocks cross-overload retry and retains only observed interruption`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        val failures = listOf(
            ({ throw InterruptedIOException("private-payload") }) to true,
            ({ throw IOException("private-payload", InterruptedException()) }) to true,
            ({ throw IOException("private-payload").apply { addSuppressed(InterruptedIOException()) } }) to true,
            ({ Thread.currentThread().interrupt(); throw secret() }) to true,
            ({ throw secret() }) to false,
            ({ throw SocketTimeoutException("private-payload") }) to false,
            ({ throw CancellationException("private-payload") }) to false
        )
        for (allowSkip in listOf(false, true)) for (bulkFirst in listOf(false, true)) {
            for ((failRead, interrupted) in failures) for (attemptRetry in listOf(true, false)) {
                var opens = 0
                var reads = 0
                var first: StrictBlobFailure? = null
                var retry: Result<Int>? = null
                var interruptedBeforeClose = false
                val stream = Probe(byteArrayOf(42), brokenClose = true, onRead = {
                    if (++reads == 1) failRead()
                }, onClose = { interruptedBeforeClose = Thread.interrupted() })
                val blob = StrictSourceBlob(source, 1, { opens++; stream })
                try {
                    val failure = assertFailsWith<StrictBlobFailure> {
                        copyStrictBlob(blob, target, allowSkip) {
                            fun read(bulk: Boolean) = if (bulk) it.read(ByteArray(1)) else it.read()
                            first = runCatching { read(bulkFirst) }.exceptionOrNull() as? StrictBlobFailure
                            Thread.interrupted()
                            if (attemptRetry) retry = runCatching { read(!bulkFirst) }
                        }
                    }
                    assertEquals(1, reads, "delegate reads (allowSkip=$allowSkip, bulkFirst=$bulkFirst)")
                    assertEquals(0, stream.consumed)
                    val errors = mutableListOf(assertNotNull(first), failure)
                    if (attemptRetry) errors += assertIs<StrictBlobFailure>(assertNotNull(retry).exceptionOrNull())
                    for (error in errors) {
                        assertEquals(site, error.site)
                        assertEquals(BlobProblem.READ, error.problem)
                        assertSafe(error)
                    }
                    assertEquals(interrupted, interruptedBeforeClose)
                    assertEquals(interrupted, Thread.currentThread().isInterrupted)
                    assertCloseAttachment(failure)
                    assertEquals(1, opens)
                    assertEquals(1, stream.closes)
                } finally {
                    Thread.interrupted()
                }
            }
        }
    }

    @Test
    fun `flag-only writer failure survives close that clears the flag and throws`() {
        for (allowSkip in listOf(false, true)) {
            val stream = Probe(byteArrayOf(), brokenClose = true, onClose = { Thread.interrupted() })
            val failure = interruptedAt(BlobProblem.WRITE) {
                copyStrictBlob(StrictSourceBlob(source, 0, { stream }), target, allowSkip) {
                    it.read()
                    Thread.currentThread().interrupt()
                }
            }
            assertCloseAttachment(failure)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only close failure prevents success`() {
        for (allowSkip in listOf(false, true)) {
            val stream = Probe(byteArrayOf(), onClose = Thread.currentThread()::interrupt)
            interruptedAt(BlobProblem.CLOSE) {
                copyStrictBlob(StrictSourceBlob(source, 0, { stream }), target, allowSkip) { it.read() }
            }
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `typed close interruption survives cause inspection without signaling early`() {
        for (allowSkip in listOf(false, true)) for (clearFlag in listOf(true, false)) {
            var opens = 0
            val getterFlags = mutableListOf<Boolean>()
            val error = object : InterruptedIOException("private-payload") {
                override val cause: Throwable?
                    get() {
                        getterFlags += if (clearFlag) Thread.interrupted() else Thread.currentThread().isInterrupted
                        return null
                    }
            }
            val stream = Probe(byteArrayOf(), onClose = { throw error })
            val blob = StrictSourceBlob(source, 0, { opens++; stream })
            val failure = interruptedAt(BlobProblem.CLOSE) {
                copyStrictBlob(blob, target, allowSkip) { assertEquals(-1, it.read()) }
            }
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(listOf(false), getterFlags)
            assertEquals(1, opens)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `verify aligns short reads and drains both sides before deciding equality`() {
        fun checkPair(left: ByteArray, right: ByteArray, length: Long?, problem: BlobProblem? = null) {
            val a = VerifyProbe(left, 4093)
            val b = VerifyProbe(right, 1139)
            val opens = mutableListOf<BlobSide>()
            val blob = StrictSourceBlob(source, length, { opens += BlobSide.SOURCE; a })
            val compare = { verifyStrictBlob(blob, target, true, { fail("present target") }) { opens += BlobSide.TARGET; b } }
            when (problem) {
                null -> assertEquals(BlobVerification.Matched, compare())
                BlobProblem.LENGTH -> verifyFailure(BlobSide.SOURCE, problem) { compare() }
                else -> verifyFailure(BlobSide.TARGET, problem) { compare() }
            }
            assertEquals(listOf(BlobSide.SOURCE, BlobSide.TARGET), opens)
            a.assertDrained()
            b.assertDrained()
        }

        val data = ByteArray(17_001) { (it * 31).toByte() }
        checkPair(data, data.copyOf(), data.size.toLong())
        checkPair(data, data.copyOf(), null)
        checkPair(byteArrayOf(), byteArrayOf(), 0)
        checkPair(data, data.copyOf().apply { this[0] = 1 }, null, BlobProblem.MISMATCH)
        checkPair(data, data.copyOf().apply { this[lastIndex] = 0 }, null, BlobProblem.MISMATCH)
        checkPair(data, data.copyOf(8_200), data.size.toLong(), BlobProblem.MISMATCH)
        checkPair(data.copyOf(8_200), data, 8_200, BlobProblem.MISMATCH)
        checkPair(data, data.copyOf(), data.size + 1L, BlobProblem.LENGTH)
    }

    @Test
    fun `verify skips ordinary source open failures only with opt-in and never opens the target`() {
        val site = BlobSite(BlobPhase.VERIFY, BlobSide.SOURCE, source)
        for (open in listOf<() -> InputStream?>({ null }, { throw secret() })) {
            var sourceOpens = 0
            var targetOpens = 0
            val blob = StrictSourceBlob(source, null, { sourceOpens++; open() })
            fun compare(allow: Boolean) = verifyStrictBlob(blob, target, allow, { true }) { targetOpens++; null }
            verifyFailure(BlobSide.SOURCE, BlobProblem.OPEN) { compare(false) }
            assertEquals(1, sourceOpens)
            assertEquals(BlobVerification.Skipped(site), compare(true))
            assertEquals(2, sourceOpens)
            assertEquals(0, targetOpens)
        }
    }

    @Test
    fun `verify does not read an incomplete pair and close failure defeats absent target skip`() {
        for (allow in listOf(false, true)) for (brokenClose in listOf(false, true)) {
            val a = VerifyProbe(byteArrayOf(4), onClose = { if (brokenClose) throw unsafeFailure() })
            val blob = StrictSourceBlob(source, 1, { a })
            var opens = 0
            var absenceChecks = 0
            fun compare() = verifyStrictBlob(blob, target, allow, { absenceChecks++; true }) { opens++; null }
            if (!allow) {
                val failure = verifyFailure(BlobSide.TARGET, BlobProblem.ABSENT) { compare() }
                if (brokenClose) assertVerifyFailure(failure.suppressed.single(), BlobSide.SOURCE, BlobProblem.CLOSE)
                else assertTrue(failure.suppressed.isEmpty())
            } else if (brokenClose) {
                verifyFailure(BlobSide.SOURCE, BlobProblem.CLOSE) { compare() }
            } else {
                assertEquals(BlobVerification.Skipped(BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, target)), compare())
            }
            assertEquals(1, opens)
            assertEquals(1, absenceChecks)
            assertEquals(0, a.reads)
            assertEquals(1, a.closes)
        }
    }

    @Test
    fun `verify reports read failure after a byte mismatch and rejects non-progress`() {
        for (stalled in listOf(false, true)) {
            val a = VerifyProbe(byteArrayOf(1, 2), 1)
            val b = VerifyProbe(byteArrayOf(8, 2), 1, onRead = {
                if (it == 2) throw unsafeFailure()
                if (stalled) 0 else null
            })
            val blob = StrictSourceBlob(source, 2, { a })
            verifyFailure(BlobSide.TARGET, BlobProblem.READ) { verifyStrictBlob(blob, target, true, { false }) { b } }
            assertEquals(if (stalled) 1 else 2, a.consumed)
            assertEquals(if (stalled) 0 else 1, b.consumed)
            assertEquals(if (stalled) 1 else 2, b.reads)
            for (stream in listOf(a, b)) {
                assertEquals(0, stream.eof)
                assertEquals(1, stream.closes)
            }
        }
    }

    @Test
    fun `verify closes both sides on match and keeps only safe close failures`() {
        val a = VerifyProbe(byteArrayOf(), onClose = { throw unsafeFailure() })
        val b = VerifyProbe(byteArrayOf(), onClose = { throw secret() })
        val blob = StrictSourceBlob(source, 0, { a })
        val failure = verifyFailure(BlobSide.TARGET, BlobProblem.CLOSE) {
            verifyStrictBlob(blob, target, isAbsent = { false }) { b }
        }
        assertVerifyFailure(failure.suppressed.single(), BlobSide.SOURCE, BlobProblem.CLOSE)
        a.assertDrained()
        b.assertDrained()
    }

    @Test
    fun `verify owns streams and preserves interruption at open read and close on either side`() {
        for (side in BlobSide.entries) for (stage in listOf(BlobProblem.OPEN, BlobProblem.READ, BlobProblem.CLOSE)) {
            for (typed in listOf(false, true)) try {
                fun signal(at: BlobSide, problem: BlobProblem) {
                    if (at != side || problem != stage) return
                    if (typed) throw object : IOException("private-payload") {
                        override val cause: Throwable
                            get() {
                                Thread.interrupted()
                                return InterruptedIOException("private-payload-cause")
                            }
                    }
                    Thread.currentThread().interrupt()
                }

                fun probe(at: BlobSide) = VerifyProbe(byteArrayOf(), onRead = { signal(at, BlobProblem.READ); null },
                    onClose = { Thread.interrupted(); signal(at, BlobProblem.CLOSE) })
                val a = probe(BlobSide.SOURCE)
                val b = probe(BlobSide.TARGET)
                var targetOpens = 0
                val blob = StrictSourceBlob(source, 0, { signal(BlobSide.SOURCE, BlobProblem.OPEN); a })
                val failure = verifyFailure(side, stage) {
                    verifyStrictBlob(blob, target, true, { false }) {
                        targetOpens++
                        signal(BlobSide.TARGET, BlobProblem.OPEN)
                        b
                    }
                }
                assertTrue(Thread.currentThread().isInterrupted)
                assertTrue(failure.suppressed.isEmpty())
                val sourceOpenFailed = side == BlobSide.SOURCE && stage == BlobProblem.OPEN
                assertEquals(if (sourceOpenFailed) 0 else 1, targetOpens)
                assertEquals(if (stage == BlobProblem.OPEN) 0 else 1, a.reads)
                assertEquals(if (stage == BlobProblem.OPEN || (stage == BlobProblem.READ && side == BlobSide.SOURCE)) 0 else 1, b.reads)
                assertEquals(if (typed && sourceOpenFailed) 0 else 1, a.closes)
                assertEquals(if (sourceOpenFailed || (typed && stage == BlobProblem.OPEN)) 0 else 1, b.closes)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `verify cannot match after interruption at target close entry`() =
        checkCloseEntryInterrupt(BlobSide.TARGET, targetPresent = true)

    @Test
    fun `verify cannot match after interruption at source close entry`() =
        checkCloseEntryInterrupt(BlobSide.SOURCE, targetPresent = true)

    @Test
    fun `verify cannot skip after interruption at source close entry`() =
        checkCloseEntryInterrupt(BlobSide.SOURCE, targetPresent = false)

    @Test
    fun `verify keeps an existing failure after interruption at source close entry`() =
        checkCloseEntryInterrupt(BlobSide.SOURCE, targetPresent = false, allowOpenFailure = false)

    private fun checkCloseEntryInterrupt(side: BlobSide, targetPresent: Boolean, allowOpenFailure: Boolean = true) {
        val closed = mutableListOf<BlobSide>()
        val cleared = mutableListOf<BlobSide>()
        fun probe(at: BlobSide) = VerifyProbe(byteArrayOf(), onClose = {
            closed += at
            if (Thread.interrupted()) cleared += at
        })

        val a = probe(BlobSide.SOURCE)
        val b = if (targetPresent) probe(BlobSide.TARGET) else null
        val blob = StrictSourceBlob(source, 0, { a })
        var injected = false
        var restored = false
        var result: Result<BlobVerification>? = null
        val worker = object : Thread() {
            override fun isInterrupted(): Boolean {
                val closing = if (b != null && b.closes == 0) BlobSide.TARGET else BlobSide.SOURCE
                if (!injected && closing == side) {
                    val caller = stackTrace.dropWhile { it.methodName != "isInterrupted" }.getOrNull(1)
                    if (caller?.className == BlobInput::class.java.name && caller.methodName == "close") {
                        // Signal at close entry, before the delegate can clear the flag.
                        injected = true
                        interrupt()
                    }
                }
                return super.isInterrupted()
            }

            override fun run() {
                result = runCatching { verifyStrictBlob(blob, target, allowOpenFailure, { true }) { b } }
                restored = super.isInterrupted()
            }
        }
        worker.isDaemon = true
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive, "verification did not finish")
        assertTrue(injected)
        assertTrue(restored)
        val sourceOnly = listOf(BlobSide.SOURCE)
        val both = listOf(BlobSide.TARGET, BlobSide.SOURCE)
        assertEquals(if (targetPresent) both else sourceOnly, closed)
        assertEquals(if (side == BlobSide.TARGET) both else sourceOnly, cleared)
        if (b == null) {
            assertEquals(0, a.reads)
            assertEquals(1, a.closes)
        } else {
            a.assertDrained()
            b.assertDrained()
        }
        val outcome = assertNotNull(result)
        val error = assertNotNull(outcome.exceptionOrNull(), "verification returned ${outcome.getOrNull()} after interruption")
        val failure = if (allowOpenFailure) assertVerifyFailure(error, side, BlobProblem.CLOSE)
        else assertVerifyFailure(error, BlobSide.TARGET, BlobProblem.ABSENT)
        assertTrue(failure.suppressed.isEmpty())
    }

    @Test
    fun `verify cannot skip target lookup interrupted on normal return`() {
        for (interruptDuringOpen in listOf(false, true)) try {
            var absenceChecks = 0
            val a = VerifyProbe(byteArrayOf(), onClose = { Thread.interrupted() })
            val blob = StrictSourceBlob(source, 0, { a })
            verifyFailure(BlobSide.TARGET, BlobProblem.OPEN) {
                verifyStrictBlob(blob, target, true, isAbsent = {
                    absenceChecks++
                    Thread.currentThread().interrupt()
                    true
                }) {
                    if (interruptDuringOpen) Thread.currentThread().interrupt()
                    null
                }
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(if (interruptDuringOpen) 0 else 1, absenceChecks)
            assertEquals(0, a.reads)
            assertEquals(1, a.closes)
        } finally {
            Thread.interrupted()
        }
    }

    private fun verifyFailure(side: BlobSide, problem: BlobProblem, run: () -> Unit): StrictBlobFailure =
        assertVerifyFailure(assertFailsWith<StrictBlobFailure>(block = run), side, problem)

    private fun assertVerifyFailure(error: Throwable, side: BlobSide, problem: BlobProblem): StrictBlobFailure =
        assertIs<StrictBlobFailure>(error).also {
            assertEquals(BlobSite(BlobPhase.VERIFY, side, if (side == BlobSide.SOURCE) source else target), it.site)
            assertEquals(problem, it.problem)
            assertSafe(it)
        }

    private class VerifyProbe(
        private val payload: ByteArray, private val chunk: Int = 1,
        private val onRead: (Int) -> Int? = { null }, private val onClose: () -> Unit = {}
    ) : InputStream() {
        var reads = 0
        var consumed = 0
        var eof = 0
        var closes = 0
        private var maxRequest = 0

        override fun read(): Int = error("expected a bounded bulk read")

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            maxRequest = maxOf(maxRequest, length)
            onRead(++reads)?.let { return it }
            if (consumed == payload.size) {
                eof++
                return -1
            }
            val count = minOf(length, chunk, payload.size - consumed)
            payload.copyInto(buffer, offset, consumed, consumed + count)
            consumed += count
            return count
        }

        override fun close() {
            closes++
            onClose()
        }

        fun assertDrained() {
            assertTrue(maxRequest in 1..8192, "requested $maxRequest bytes")
            assertEquals(payload.size, consumed)
            assertEquals(1, eof)
            assertEquals(1, closes)
        }
    }

    private fun interruptedAt(problem: BlobProblem, copy: () -> BlobCopy): StrictBlobFailure = try {
        val failure = assertFailsWith<StrictBlobFailure> { copy() }
        assertTrue(Thread.currentThread().isInterrupted)
        val site = if (problem == BlobProblem.WRITE) BlobSite(BlobPhase.COPY, BlobSide.TARGET, target)
        else BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        assertEquals(site, failure.site)
        assertEquals(problem, failure.problem)
        assertSafe(failure)
        failure
    } finally {
        Thread.interrupted()
    }

    private fun assertCloseAttachment(failure: StrictBlobFailure) {
        val release = assertIs<StrictBlobFailure>(failure.suppressed.single())
        assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source), release.site)
        assertEquals(BlobProblem.CLOSE, release.problem)
        assertSafe(release)
    }

    private class Probe(
        private val payload: ByteArray, private val brokenRead: Boolean = false, private val brokenClose: Boolean = false,
        private val onEof: () -> Unit = {}, private val onClose: () -> Unit = {}, private val onRead: () -> Unit = {}
    ) : InputStream() {
        var consumed = 0
        var eof = 0
        var closes = 0

        override fun read(): Int {
            onRead()
            if (brokenRead) throw unsafeFailure()
            if (consumed < payload.size) return payload[consumed++].toInt() and 255
            eof++
            onEof()
            return -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val next = read()
            if (next < 0) return -1
            buffer[offset] = next.toByte()
            return 1
        }

        override fun close() {
            closes++
            onClose()
            if (brokenClose) throw unsafeFailure()
        }
    }

    private fun assertSafe(error: StrictBlobFailure) {
        assertNull(error.cause)
        assertFalse(error.stackTraceToString().contains("private-payload"))
    }

    companion object {
        private fun unsafeFailure() =
            BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, BlobIdentity("private-payload", "forged"))
                .failure(BlobProblem.ABSENT).apply {
                    initCause(secret())
                    addSuppressed(secret())
                }

        private fun secret() = IOException("/private-payload", IOException("private-payload-cause")).apply {
            addSuppressed(IOException("private-payload-suppressed"))
        }
    }
}
