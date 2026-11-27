package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.datastore.test.SerializedStateBackup
import maryk.datastore.test.NumericTableRecord
import maryk.datastore.test.UniqueModel
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.StateBackupArchiveWriter
import maryk.datastore.shared.backupState
import maryk.datastore.shared.openStateBackupArchive
import maryk.datastore.shared.restoreState
import maryk.lib.exceptions.ParseException
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StateBackupArchiveTest {
    @Test
    fun archiveWriterRejectsValuesTheStoreCannotRestore() = runTest {
        val model = SimpleMarykModel
        var published = false
        val writer = StateBackupArchiveWriter(mapOf(1u to model), {}, { published = true })
        val name = model.Meta.name
        writer.begin(DataStoreStateBackupManifest(listOf(name), mapOf(name to model.Meta.version.major)))
        val values = model.create { value with "invalid" }
        @Suppress("UNCHECKED_CAST")
        val record = ValuesWithMetaData(model.key(values), values, 1uL, 1uL, false) as ValuesWithMetaData<IsRootDataModel>
        assertFailsWith<RequestException> {
            writer.write(DataStoreStateBackupChunk(name, listOf(record)))
            writer.complete()
        }
        assertEquals(false, published)
    }

    @Test
    fun archiveWriterRejectsAKeyThatDisagreesWithTheRecord() = runTest {
        val model = NumericTableRecord
        var published = false
        val writer = StateBackupArchiveWriter(mapOf(1u to model), {}, { published = true })
        val name = model.Meta.name
        writer.begin(DataStoreStateBackupManifest(listOf(name), mapOf(name to model.Meta.version.major)))
        val key = model.key(model.create { id with 1u })
        val wrongValues = model.create { id with 2u }
        @Suppress("UNCHECKED_CAST")
        val badRecord = ValuesWithMetaData(key, wrongValues, 1uL, 1uL, false) as ValuesWithMetaData<IsRootDataModel>
        assertFailsWith<RequestException> {
            writer.write(DataStoreStateBackupChunk(name, listOf(badRecord)))
            writer.complete()
        }
        assertEquals(false, published)
    }

    private val models = mapOf(1u to SimpleMarykModel)
    private fun store() = InMemoryDataStore.open(dataModelsById = models)
    private fun input(bytes: ByteArray): suspend (Int) -> ByteArray {
        var position = 0
        return { size ->
            val end = minOf(bytes.size, position + minOf(size, 7))
            bytes.copyOfRange(position, end).also { position = end }
        }
    }

    @Test
    fun emptyModelRegistryArchiveRoundTripHasNoRoutingModel() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = emptyMap())
        val target = InMemoryDataStore.open(dataModelsById = emptyMap())
        try {
            val frames = mutableListOf<ByteArray>()
            val manifest = source.backupState(StateBackupArchiveWriter(emptyMap(), { frames += it }, {}))
            assertTrue(manifest.modelNames.isEmpty())
            val bytes = frames.reduce { a, b -> a + b }
            val restored = target.restoreState(openStateBackupArchive(emptyMap(), input(bytes)))
            assertEquals(0, restored.models)
            assertEquals(0uL, restored.records)
        } finally { source.close(); target.close() }
    }

    @Test
    fun archiveMustNotSilentlyDropFieldsUnknownToAnOlderCompatibleMajor() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to EvolvedStateArchiveModel))
        val target = store()
        try {
            source.execute(EvolvedStateArchiveModel.add(EvolvedStateArchiveModel.create {
                value with "ha evolved schema"
                additionalValue with "must survive or fail"
            }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(source.dataModelsById, { frames += it }, {}))
            val bytes = frames.reduce { a, b -> a + b }
            assertFailsWith<ParseException> { target.restoreState(openStateBackupArchive(models, input(bytes))) }
            val logical = SerializedStateBackup(source)
            source.backupState(logical)
            assertFailsWith<ParseException> { target.restoreState(logical) }
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally { source.close(); target.close() }
    }

    @Test
    fun directStateBackupDoesNotReinterpretAnIncompatibleFieldWithTheSameWireType() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedArchiveRecord))
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to UnsignedArchiveRecord))
        try {
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val state = SerializedStateBackup(source)
            source.backupState(state)
            assertFailsWith<RequestException> { target.restoreState(state) }
            assertTrue(target.execute(UnsignedArchiveRecord.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoringAnArchiveDecodedWithItsSourceSchemaRejectsSameWireTypeMismatch() = runTest {
        val sourceModels = mapOf(1u to SignedArchiveRecord)
        val source = InMemoryDataStore.open(dataModelsById = sourceModels)
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to UnsignedArchiveRecord))
        try {
            assertEquals(SignedArchiveRecord.Meta.name, UnsignedArchiveRecord.Meta.name)
            assertEquals(SignedArchiveRecord.Meta.version.major, UnsignedArchiveRecord.Meta.version.major)
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(sourceModels, { frames += it }, {}))
            val archive = frames.reduce(ByteArray::plus)
            val reader = openStateBackupArchive(sourceModels, input(archive))
            assertFailsWith<RequestException> { target.restoreState(reader) }
            assertTrue(target.execute(UnsignedArchiveRecord.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun archiveWriterRejectsAnAmbiguousModelRegistry() = runTest {
        val name = SignedArchiveRecord.Meta.name
        assertFailsWith<RequestException> {
            StateBackupArchiveWriter(mapOf(1u to SignedArchiveRecord, 2u to UnsignedArchiveRecord), {}, {}).begin(
                DataStoreStateBackupManifest(listOf(name), mapOf(name to SignedArchiveRecord.Meta.version.major))
            )
        }
    }

    @Test
    fun archiveReaderRejectsAnAmbiguousModelRegistry() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedArchiveRecord))
        try {
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(source.dataModelsById, { frames += it }, {}))
            val bytes = frames.reduce { a, b -> a + b }
            assertFailsWith<RequestException> {
                openStateBackupArchive(mapOf(1u to SignedArchiveRecord, 2u to UnsignedArchiveRecord), input(bytes))
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun archiveRejectsUnregisteredOrIncompatibleModelsBeforeDecoding() = runTest {
        val source = store()
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha schema boundary" }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(models, { frames += it }, {}))
            val bytes = frames.reduce { a, b -> a + b }
            assertFailsWith<RequestException> { openStateBackupArchive(mapOf(1u to IncompatibleStateArchiveModel), input(bytes)) }
            assertFailsWith<RequestException> { openStateBackupArchive(emptyMap(), input(bytes)) }
            val logical = SerializedStateBackup(source)
            source.backupState(logical)
            val mismatchedWriter = StateBackupArchiveWriter(mapOf(1u to IncompatibleStateArchiveModel), {}, {})
            mismatchedWriter.begin(DataStoreStateBackupManifest(listOf(SimpleMarykModel.Meta.name), mapOf(SimpleMarykModel.Meta.name to 2u.toUShort())))
            assertFailsWith<RequestException> { logical.read { mismatchedWriter.write(it) } }
            assertFailsWith<IllegalStateException> { mismatchedWriter.complete() }
        } finally { source.close() }
    }

    @Test
    fun archiveWriterRejectsUnrestorableOrderBeforePublishing() = runTest {
        val source = store()
        try {
            source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha first" },
                SimpleMarykModel.create { value with "ha second" },
            ))
            val logical = SerializedStateBackup(source)
            source.backupState(logical)
            val archiveModels = models + (2u to UniqueModel)
            val manifest = DataStoreStateBackupManifest(
                archiveModels.values.map { it.Meta.name },
                archiveModels.values.associate { it.Meta.name to it.Meta.version.major },
            )
            logical.read { chunk ->
                val first = chunk.copy(records = listOf(chunk.records.first()), allocations = emptyMap())
                val second = chunk.copy(records = listOf(chunk.records.last()), allocations = emptyMap())
                val laterModel = DataStoreStateBackupChunk(UniqueModel.Meta.name, emptyList())
                for (invalid in listOf(
                    listOf(first, first),
                    listOf(second, first),
                    listOf(chunk.copy(records = chunk.records.reversed())),
                    listOf(laterModel, first),
                )) {
                    var published = false
                    val writer = StateBackupArchiveWriter(archiveModels, {}, { published = true })
                    writer.begin(manifest)
                    assertFailsWith<RequestException> { invalid.forEach { writer.write(it) } }
                    assertFailsWith<IllegalStateException> { writer.complete() }
                    assertTrue(!published)
                }
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun boundedArchiveRoundTripAndSingleUseReader() = runTest {
        val source = store()
        val target = store()
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha archive" }))
            val frames = mutableListOf<ByteArray>()
            var published = false
            val writer = StateBackupArchiveWriter(models, { frames += it }, { published = true })
            source.backupState(writer)
            assertTrue(published)
            val bytes = frames.reduce { a, b -> a + b }
            val reader = openStateBackupArchive(models, input(bytes))
            assertEquals(1uL, target.restoreState(reader).records)
            assertEquals(source.execute(SimpleMarykModel.scan(allowTableScan = true)).values,
                target.execute(SimpleMarykModel.scan(allowTableScan = true)).values)
            assertFailsWith<IllegalStateException> { reader.read {} }
            assertFailsWith<IllegalStateException> { writer.complete() }
        } finally { source.close(); target.close() }
    }

    @Test
    fun rejectsCorruptionTruncationReorderedFramesAndTrailingBytes() = runTest {
        val source = store()
        try {
            source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha archive one" },
                SimpleMarykModel.create { value with "ha archive two" },
            ))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(models, { frames += it }, {}), DataStoreStateBackupOptions(batchSize = 1u))
            val valid = frames.reduce { a, b -> a + b }
            val corrupt = valid.copyOf().also { it[frames[0].size + frames[1].size + 12] = (it[frames[0].size + frames[1].size + 12].toInt() xor 1).toByte() }
            val reordered = (listOf(frames[0], frames[1], frames[3], frames[2], frames[4])).reduce { a, b -> a + b }
            val hugeLength = valid.copyOf().also { bytes ->
                val offset = frames[0].size + 4
                bytes[offset] = 127
                repeat(3) { bytes[offset + it + 1] = (-1).toByte() }
            }
            val obsoleteMagic = valid.copyOf().also { it["MARYK-STATE-".length] = '1'.code.toByte() }
            for (invalid in listOf(obsoleteMagic, corrupt, valid.copyOf(valid.size - 1), reordered, valid + byteArrayOf(1), hugeLength)) {
                val target = store()
                try {
                    assertFailsWith<RequestException> { target.restoreState(openStateBackupArchive(models, input(invalid))) }
                } finally { target.close() }
            }
        } finally { source.close() }
    }
}

internal object SignedArchiveRecord : RootDataModel<SignedArchiveRecord>(name = "ArchiveRecord") {
    val value by number(1u, type = SInt32)
}

internal object UnsignedArchiveRecord : RootDataModel<UnsignedArchiveRecord>(name = "ArchiveRecord") {
    val value by number(1u, type = UInt32)
}

private object IncompatibleStateArchiveModel : RootDataModel<IncompatibleStateArchiveModel>(
    name = SimpleMarykModel.Meta.name,
    version = Version(2),
) {
    val value by string(1u)
}

private object EvolvedStateArchiveModel : RootDataModel<EvolvedStateArchiveModel>(
    name = SimpleMarykModel.Meta.name,
    version = Version(1, 1),
) {
    val value by string(1u)
    val additionalValue by string(2u, required = false)
}
