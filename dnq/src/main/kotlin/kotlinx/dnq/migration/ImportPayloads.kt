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

import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.hashBlobStringExact
import java.io.InputStream
import java.util.Arrays

internal fun checkImportActive() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Xodus import interrupted")
}

/** A failed writer must not count any of the values in its batch. */
internal class ImportValueCounts {
    var properties = 0L
    var blobs = 0L
    var skipped = 0L

    fun add(batch: ImportValueCounts) {
        properties += batch.properties
        blobs += batch.blobs
        skipped += batch.skipped
    }
}

/** The source adapter classifies acquisition failures. Only the bound model knows whether omission is safe. */
internal class ImportPayloads(
    private val allowOpenFailure: Boolean,
    private val required: Map<String, Set<String>>,
) {
    private val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(DEFAULT_BUFFER_SIZE) }

    fun open(payload: ImportPayload, id: ImportId, name: String): InputStream? {
        checkImportActive()
        val size = payload.size
        check(size == null || size in 0..(Int.MAX_VALUE - 8L)) { "Invalid payload length at $id.$name" }
        val stream = payload.open() ?: run {
            checkImportActive()
            check(allowOpenFailure && name !in required[id.type].orEmpty()) { "Unreadable payload $id.$name" }
            return null
        }
        return stream
    }

    /** The native blob constructor requires the whole byte array. Never read or re-encode TEXT a second time. */
    fun read(payload: ImportPayload, id: ImportId, name: String): ByteArray? {
        val data = open(payload, id, name)?.use { input ->
            checkImportActive()
            val length = payload.size?.toInt() ?: return@use input.readAllBytes()
            val bytes = input.readNBytes(length)
            check(bytes.size == length && input.read() == -1) { "Payload length mismatch at $id.$name" }
            bytes
        } ?: return null
        checkImportActive()
        return data
    }

    fun textHash(data: ByteArray, id: ImportId, name: String): Int = try {
        hashBlobStringExact(data)
    } catch (failure: Exception) {
        throw IllegalStateException("Unreadable TEXT $id.$name", failure)
    }

    /** Compare at most one source chunk at a time. Drain after mismatch to expose later read failures. */
    fun verify(
        source: InputStream, recordedSize: Long?, id: ImportId, name: String, text: Boolean, target: VertexEntityImpl,
    ) {
        val size = blobSizeProperty(name)
        val hash = blobHashProperty(name)
        check(target.checkPropertyAccess(name) && target.checkPropertyAccess(size) &&
            (!text || target.checkPropertyAccess(hash))) { "Inaccessible payload $id.$name" }
        val bytes = target.getProperty<RecordBytes>(name)?.toStream() ?: error("Missing payload $id.$name")
        val chunk = buffer
        var offset = 0L
        var matches = true
        while (true) {
            checkImportActive()
            val count = source.read(chunk)
            if (count == -1) break
            check(count in 1..chunk.size) { "Invalid payload read at $id.$name" }
            val end = offset + count
            if (matches) matches = end <= bytes.size &&
                Arrays.equals(bytes, offset.toInt(), end.toInt(), chunk, 0, count)
            offset = end
        }
        check(matches && offset == bytes.size.toLong() && (recordedSize == null || recordedSize == offset) &&
            target.getProperty<Any>(size) == offset && (!text || target.getProperty<Any>(hash) == textHash(bytes, id, name))) {
            "Payload mismatch at $id.$name"
        }
    }
}
