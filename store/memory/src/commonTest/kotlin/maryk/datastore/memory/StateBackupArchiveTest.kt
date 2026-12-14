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
import maryk.datastore.shared.StateArchiveFormat
import maryk.datastore.shared.StateBackupArchiveWriter
import maryk.datastore.shared.backupState
import maryk.datastore.shared.openStateBackupArchive
import maryk.datastore.shared.restoreState
import maryk.lib.exceptions.ParseException
import maryk.test.models.CompleteMarykModel
import maryk.test.models.ModelWithDependents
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
            // The archive now rejects the wrong source schema before reading a single record.
            assertFailsWith<RequestException> { openStateBackupArchive(models, input(bytes)) }
            assertFailsWith<RequestException> { target.restoreState(openStateBackupArchive(input(bytes))) }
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
    fun embeddedDefinitionsRestoreWithoutTheApplicationRegistryAndAcrossModelIds() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedArchiveRecord))
        val target = InMemoryDataStore.open(dataModelsById = mapOf(93u to SignedArchiveRecord))
        try {
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(source.dataModelsById, { frames += it }, {}))
            assertEquals("MARYK-STATE-3\n", frames.first().decodeToString())
            val archive = frames.reduce(ByteArray::plus)
            assertEquals(1uL, target.restoreState(openStateBackupArchive(input(archive))).records)
            val row = target.execute(SignedArchiveRecord.scan(allowTableScan = true)).values.single()
            assertEquals(-4, row.values { value })
        } finally { source.close(); target.close() }
    }

    @Test
    fun namedEnumDependenciesSurviveDynamicSchemaReconstruction() = runTest {
        // Each root reaches two named enums with the same numeric cases. Both names are
        // needed to reproduce the original schema identity after reading the catalogue.
        val registry = mapOf(1u to CompleteMarykModel, 2u to ModelWithDependents)
        val names = registry.values.map { it.Meta.name }
        val manifest = DataStoreStateBackupManifest(names, registry.values.associate { it.Meta.name to it.Meta.version.major })
        val frames = mutableListOf<ByteArray>()
        val writer = StateBackupArchiveWriter(registry, { frames += it }, {})
        writer.begin(manifest)
        writer.complete()
        val bytes = frames.reduce(ByteArray::plus)
        for (reader in listOf(openStateBackupArchive(input(bytes)), openStateBackupArchive(registry, input(bytes)))) {
            assertEquals(manifest, reader.manifest)
            reader.read { error("Expected empty models") }
        }
    }

    @Test
    fun legacyArchivesRequireExplicitOriginalDefinitions() = runTest {
        val source = store()
        val target = store()
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha old" }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(models, { frames += it }, {}, format = StateArchiveFormat.V2))
            assertEquals("MARYK-STATE-2\n", frames.first().decodeToString())
            val archive = frames.reduce(ByteArray::plus)
            assertFailsWith<RequestException> { openStateBackupArchive(input(archive)) }
            assertEquals(1uL, target.restoreState(openStateBackupArchive(models, input(archive))).records)
        } finally { source.close(); target.close() }
    }

    @Test
    fun wrongCaptureDefinitionIsRejectedEvenForAnEmptyModel() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedArchiveRecord))
        try {
            val writer = StateBackupArchiveWriter(mapOf(1u to UnsignedArchiveRecord), { error("Unexpected output") }, {})
            assertFailsWith<RequestException> { source.backupState(writer) }
        } finally { source.close() }
    }

    @Test
    fun cannotOpenSignedValuesWithAnUnsignedSourceRegistry() = runTest {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedArchiveRecord))
        try {
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(source.dataModelsById, { frames += it }, {}))
            val wrongRegistry = mapOf(93u to UnsignedArchiveRecord)
            assertFailsWith<RequestException> {
                openStateBackupArchive(wrongRegistry, input(frames.reduce(ByteArray::plus)))
            }
        } finally { source.close() }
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
    fun incompatibleLaterModelRejectsTheArchiveBeforeAnyRecordsAreReadOrRestored() = runTest {
        val sourceModels = mapOf(1u to ArchiveFirstRecord, 2u to SignedArchiveRecord)
        val source = InMemoryDataStore.open(dataModelsById = sourceModels)
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to ArchiveFirstRecord, 2u to UnsignedArchiveRecord))
        try {
            source.execute(ArchiveFirstRecord.add(ArchiveFirstRecord.create { value with "first" }))
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(sourceModels, { frames += it }, {}))
            val read = input(frames.reduce(ByteArray::plus))
            var reads = 0
            val reader = openStateBackupArchive(sourceModels) { size ->
                reads++
                read(size)
            }
            assertEquals(listOf(ArchiveFirstRecord.Meta.name, SignedArchiveRecord.Meta.name), reader.manifest.modelNames)
            val manifestReads = reads

            assertFailsWith<RequestException> { target.restoreState(reader) }
            assertTrue(target.execute(ArchiveFirstRecord.scan(allowTableScan = true)).values.isEmpty())
            assertEquals(manifestReads, reads)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun stateArchiveAllowsACompatibleOptionalFieldOnTheTarget() = runTest {
        val source = store()
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to EvolvedStateArchiveModel))
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha old" }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(models, { frames += it }, {}))
            val reader = openStateBackupArchive(models, input(frames.reduce(ByteArray::plus)))
            assertEquals(1uL, target.restoreState(reader).records)
            val restored = target.execute(EvolvedStateArchiveModel.scan(allowTableScan = true)).values.single()
            assertEquals("ha old", restored.values { value })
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
            val (first, second, footer) = frames.takeLast(3)
            val reordered = (frames.dropLast(3) + listOf(second, first, footer)).reduce(ByteArray::plus)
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

private object ArchiveFirstRecord : RootDataModel<ArchiveFirstRecord>() {
    val value by string(1u)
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
