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

import jetbrains.exodus.entitystore.youtrackdb.YTDBComparableSet
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityId
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import mu.KotlinLogging
import java.io.InputStream
import kotlin.time.Duration
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
private val log = KotlinLogging.logger { }

/**
 * Checks original source names against mapped target names using the same pure, deterministic
 * [mapPropertyName] as the copier. Identity is the default. Only ordinary properties are mapped.
 * Both copier collision guards apply before filtering. Only unchanged names retain the store's
 * identity filtering. Callback exceptions, collision refusals and mismatches reach the caller.
 */
fun checkDataIsSame(
    xStore: PersistentEntityStore,
    oStore: YTDBPersistentEntityStore,
    xEntityIdToOEntityId: Map<EntityId, YTDBEntityId>,
    mapPropertyName: (String) -> String = { it }
): DataAfterMigrationCheckingStats {
    return DataAfterMigrationChecker(
        xStore, oStore, xEntityIdToOEntityId, mapPropertyName = mapPropertyName
    ).checkDataIsSame()
}

data class DataAfterMigrationCheckingStats(
    val checkEntityTypesDuration: Duration,

    val checkEntitiesDuration: Duration,
    val findEntitiesDuration: Duration,
    val checkPropertiesDuration: Duration,
    val checkBlobsDuration: Duration,
    val checkLinksDuration: Duration
)

@OptIn(ExperimentalStdlibApi::class)
internal class DataAfterMigrationChecker(
    private val xStore: PersistentEntityStore,
    private val oStore: YTDBPersistentEntityStore,
    private val xEntityIdToOEntityId: Map<EntityId, YTDBEntityId>,
    private val printProgressAtLeastOnceIn: Int = 5_000,
    private val mapPropertyName: (String) -> String = { it }
) {
    private var findEntitiesDuration = Duration.Companion.ZERO
    private var checkPropertiesDuration = Duration.Companion.ZERO
    private var checkBlobsDuration = Duration.Companion.ZERO
    private var checkLinksDuration = Duration.Companion.ZERO

    fun checkDataIsSame(): DataAfterMigrationCheckingStats {
        checkSequences()
        val checkEntityTypesDuration = measureTime {
            checkEntityTypes()
        }
        val checkEntitiesDuration = measureTime {
            checkPropertiesBlobsAndLinks()
        }
        return DataAfterMigrationCheckingStats(
            checkEntityTypesDuration = checkEntityTypesDuration,

            checkEntitiesDuration = checkEntitiesDuration,
            findEntitiesDuration = findEntitiesDuration,
            checkPropertiesDuration = checkPropertiesDuration,
            checkBlobsDuration = checkBlobsDuration,
            checkLinksDuration = checkLinksDuration
        )
    }

    private fun checkSequences() {
        val expected = migrationSequenceState(xStore)
        val actual = oStore.withReadonlyTx { tx ->
            val values = linkedMapOf<String, Long>()
            tx.g().yql("SELECT name AS name, value AS value FROM OSequence").use { rows ->
                for (result in rows) {
                    val row = result as Map<*, *>
                    val name = row["name"] as String
                    check(values.put(name, (row["value"] as Number).toLong()) == null) {
                        "Duplicate persisted target sequence $name"
                    }
                }
            }
            values
        }
        require(expected == actual) { "Sequence state differs. Expected: $expected, actual: $actual" }
    }

    private fun checkEntityTypes() {
        log.info { "1. Check entity types" }
        xStore.withReadonlyTx { xTx ->
            oStore.withReadonlyTx { oTx ->
                val xTypes = xTx.entityTypes.toSet()
                val oTypes = oTx.entityTypes.toSet()
                    .filterNot { it.contains(YTDBVertexEntity.EDGE_CLASS_SUFFIX) } - oEntityStoreExtraEntityTypes
                log.info { "xStore entity types: ${xTypes.size}" }
                log.info { "oStore entity types excluding extra types: ${xTypes.size}" }
                when {
                    xTypes.size > oTypes.size || !oTypes.containsAll(xTypes) -> throw IllegalStateException("oStore is missing the following entity types from xStore: ${xTypes - oTypes}")
                    oTypes.size > xTypes.size -> throw IllegalStateException("xStore is missing the following entity types from oStore: ${oTypes - xTypes}")
                    else -> Unit
                }
            }
        }
    }

    private fun checkPropertiesBlobsAndLinks() {
        log.info { "2. Check properties, blobs and links" }
        xStore.withReadonlyTx { xTx ->
            val entityTypes = xTx.entityTypes.toSet()
            log.info { "${entityTypes.size} entity types to process" }
            entityTypes.forEachIndexed { typeIdx, type ->
                val xEntities = xTx.getAll(type)

                val xSize = xEntities.size()
                log.info { "${typeIdx}/${entityTypes.size} $type $xSize entities to process" }
                val oSize = oStore.withReadonlyTx { oTx -> oTx.getAll(type).size() }
                require(xSize == oSize) { "different number of $type entities. xStore - $xSize, oStore - $oSize" }

                var lastProgressPrintedAt = System.currentTimeMillis()
                var propsCount = 0L
                var blobsCount = 0L
                var linksCount = 0L
                fun printProgress(entityIdx: Int) {
                    if (System.currentTimeMillis() - lastProgressPrintedAt > printProgressAtLeastOnceIn) {
                        log.info { "${typeIdx}/${entityTypes.size} $type $entityIdx/$xSize has been processed, properties processed: $propsCount, blobs processed: $blobsCount, links processed: $linksCount" }
                        lastProgressPrintedAt = System.currentTimeMillis()
                    }
                }
                xEntities.forEachIndexed { entityIdx, xodusEntity ->
                    // oStore does not close resultSets, it causes a flood in the log and out of memory crash,
                    // so we have to process entity by entity until it is fixed :(
                    oStore.withReadonlyTx { oTx ->
                        val (ytdbEntity, findEntityDuration) = measureTimedValue {
                            oTx.getEntity(xEntityIdToOEntityId.getValue(xodusEntity.id))
                        }
                        findEntitiesDuration += findEntityDuration

                        checkPropertiesDuration += measureTime {
                            val names = mappedPropertyNames(xodusEntity, mapPropertyName)
                            val validIdentityName = YTDBVertexEntity.validPropertyNamesPredicate(ytdbEntity)
                            for ((propName, targetName) in names) {
                                if (propName == targetName && !validIdentityName(targetName)) continue
                                val xodusValue = xodusEntity.getProperty(propName)
                                val ytdbValue = ytdbEntity.getProperty(targetName)
                                withEntityFieldExceptionLogging(xodusEntity, propName, "property") {
                                    when {
                                        xodusValue is ComparableSet<*> -> {
                                            checkSets(
                                                setsInfo = "$type $entityIdx/$xSize ${xodusEntity.id} $propName sets",
                                                xSet = xodusValue.toSet(),
                                                oSet = (ytdbValue as YTDBComparableSet<*>).toSet()
                                            )
                                        }

                                        xodusValue is String -> {
                                            checkStrings(
                                                strsInfo = "$type $entityIdx/$xSize ${xodusEntity.id} $propName strings",
                                                xStr = xodusValue,
                                                oStr = ytdbValue as String,
                                                xGetRawBytes = { xodusEntity.getRawProperty(propName)?.bytesUnsafe!! }
                                            )
                                        }

                                        else -> {
                                            require(
                                                (xodusValue == null && ytdbValue == null) || xodusValue?.compareTo(
                                                    ytdbValue
                                                ) == 0
                                            ) {
                                                """
                                                $type $entityIdx/$xSize ${xodusEntity.id} $propName properties are different. 
                                                xStore type: ${xodusValue?.javaClass}, oStore type: ${ytdbValue?.javaClass}
                                                xStore value: '${xodusValue}', oStore value: '${ytdbValue}'
                                                comparison result ${xodusValue?.compareTo(ytdbValue)}
                                            """.trimIndent()
                                            }
                                        }
                                    }
                                }
                                propsCount++
                                printProgress(entityIdx)
                            }
                        }

                        checkBlobsDuration += measureTime {
                            for (blobName in xodusEntity.blobNames) {
                                withEntityFieldExceptionLogging(xodusEntity, blobName, "blob") {
                                    checkBlobs(
                                        blobsInfo = "$type $entityIdx/$xSize ${xodusEntity.id} $blobName blobs",
                                        xBlob = xodusEntity.getBlob(blobName),
                                        oBlob = ytdbEntity.getBlob(blobName)
                                    )
                                }
                                blobsCount++
                                printProgress(entityIdx)
                            }
                        }

                        checkLinksDuration += measureTime {
                            for (linkName in xodusEntity.linkNames) {
                                withEntityFieldExceptionLogging(xodusEntity, linkName, "link") {
                                    val xTargetEntities = xodusEntity.getLinks(linkName).filter { xTargetEntity ->
                                        // filter "dead" links
                                        try {
                                            xTx.getEntity(xTargetEntity.id)
                                            true
                                        } catch (e: EntityRemovedInDatabaseException) {
                                            false
                                        }
                                    }.map { it.id.toString() }.toSet()
                                    val oTargetEntities = ytdbEntity.getLinks(linkName).map { it.id.toString() }.toSet()
                                    require(
                                        xTargetEntities.size == oTargetEntities.size
                                                && xTargetEntities.containsAll(oTargetEntities)
                                                && oTargetEntities.containsAll(xTargetEntities)
                                    ) {
                                        "$type $entityIdx/$xSize ${xodusEntity.id} $linkName links are different. xStore: ${xTargetEntities.size}, oStore: ${oTargetEntities.size}"
                                    }
                                    linksCount += oTargetEntities.size
                                }
                                printProgress(entityIdx)
                            }
                        }
                    }
                    printProgress(entityIdx)
                }
            }
        }
    }

    private fun withEntityFieldExceptionLogging(
        entity: Entity,
        propertyName: String,
        fieldType: String,
        code: () -> Unit
    ) {
        try {
            code()
        } catch (e: IllegalStateException) {
//            it's valid fail with all property info logged
            throw e
        } catch (e: Throwable) {
            log.error("Failed to verify $fieldType ${entity.type}-${entity.id.localId}:$propertyName")
            throw e
        }
    }

    private fun checkStrings(strsInfo: String, xStr: String, oStr: String, xGetRawBytes: () -> ByteArray) {
        if (xStr == oStr) {
            return
        }

        // if they are not equal, it may be because of the broken Classic Xodus string
        // let's try to fix it
        val xFixedStr = migrationStringRoundTrip(xStr)

        require(xFixedStr == oStr) {
            val rawBytes = xGetRawBytes().toHexString()
            val xHex = xStr.encodeToByteArray(throwOnInvalidSequence = false).toHexString()
            val xFixedHex = xFixedStr.encodeToByteArray(throwOnInvalidSequence = false).toHexString()
            val oHex = oStr.encodeToByteArray(throwOnInvalidSequence = false).toHexString()
            """
                $strsInfo are different. 
                xStore: '${xStr}'
                xStore fixed: '${xFixedStr}'
                oStore: '${oStr}'
                xStore bytes: '${xHex}'
                xStore fixed bytes: '${xFixedHex}'
                oStore bytes: '${oHex}'
                xStore raw bytes: '${rawBytes}'
            """.trimIndent()
        }
    }

    private fun checkSets(setsInfo: String, xSet: Set<*>, oSet: Set<*>) {
        if (xSet.containsAll(oSet) && oSet.containsAll(xSet)) {
            return
        }

        // xSet may contain some broken Classic Xodus strings
        // let's fix them and try again
        val fixedXSet = xSet.map {
            if (it is String) {
                migrationStringRoundTrip(it)
            } else {
                it
            }
        }.toSet()

        val xSetRemainder = fixedXSet - oSet
        val oSetRemainder = oSet - fixedXSet

        check(xSetRemainder.isEmpty() && oSetRemainder.isEmpty()) {
            """
                $setsInfo are different
                xStore: ${xSet.map { it.toString() }.sorted().joinToString(", ")}
                oStore: ${oSet.map { it.toString() }.sorted().joinToString(", ")}
                xStore - oStore: ${xSetRemainder.map { it.toString() }.sorted().joinToString(", ")}
                oStore - xStore: ${oSetRemainder.map { it.toString() }.sorted().joinToString(", ")}
            """.trimIndent()
        }
    }

    private fun checkBlobs(blobsInfo: String, xBlob: InputStream?, oBlob: InputStream?) {
        if (xBlob == null && oBlob == null) return

        val xBytes = xBlob?.readAllBytes()
        val oBytes = oBlob?.readAllBytes()
        check(xBytes.contentEquals(oBytes)) {
            val xHex = xBytes?.toHexString()
            val oHex = oBytes?.toHexString()
            """
                $blobsInfo are different
                xStore: $xHex
                oStore: $oHex
            """.trimIndent()
        }
    }
}

internal fun migrationStringRoundTrip(value: String): String =
    value.encodeToByteArray(throwOnInvalidSequence = false).decodeToString(throwOnInvalidSequence = true)

private val oEntityStoreExtraEntityTypes = setOf(
    "ORole",
    "E",
    "OIdentity",
    "OFunction",
    "V",
    "OTriggered",
    "ORestricted",
    "OSchedule",
    "OSequence",
    "OSecurityPolicy",
    "OUser",
    "O"
)