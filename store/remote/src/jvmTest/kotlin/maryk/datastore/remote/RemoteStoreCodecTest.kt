package maryk.datastore.remote

import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.Requests
import maryk.core.query.requests.scan
import maryk.core.exceptions.RequestException
import kotlinx.coroutines.CancellationException
import maryk.core.models.DataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.models.serializers.IsObjectDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteStoreCodecTest {
    @Test
    fun protobufAdmissionBudgetIsCheckedDuringNestedDecode() {
        val request = Requests(SimpleMarykModel.scan(allowTableScan = true))
        fun context() = RequestContext(DefinitionsContext(mutableMapOf(
            SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel),
        )))
        val bytes = RemoteStoreCodec.encode(Requests.Serializer, request, context())
        val limited = context().also { it.remainingProtoBufFields = 1 }
        assertFailsWith<RequestException> { RemoteStoreCodec.decode(Requests.Serializer, bytes, limited) }
        assertEquals(1, RemoteStoreCodec.decode(Requests.Serializer, bytes, context()).requests.size)
    }

    @Test
    fun schemaAdvertisementRejectsConflictingEmbeddedModelsWithTheSameName() {
        val failure = assertFailsWith<IllegalArgumentException> {
            RemoteDataStore.collectDefinitions(listOf(BooleanPayload, NumericPayload))
        }
        assertTrue(failure.message.orEmpty().contains("SharedPayload"))
    }

    @Test
    fun schemaAdvertisementSharesIdenticalEmbeddedDefinitions() {
        val definitions = RemoteDataStore.collectDefinitions(listOf(BooleanPayload, EquivalentBooleanPayload)).definitions
        assertEquals(listOf("SharedPayload", "BooleanPayload", "EquivalentBooleanPayload"), definitions.map { it.Meta.name })
    }
    @Test
    fun stateBackupCapabilityIsAdditiveAndDefaultsOffForOlderServers() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(listOf(SimpleMarykModel)),
            modelIds = listOf(RemoteStoreModelId(1u, SimpleMarykModel.Meta.name)),
            keepAllVersions = false, supportsFuzzyQualifierFiltering = false, supportsSubReferenceFiltering = false,
        )
        val legacy = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        assertFalse(RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, legacy, DefinitionsConversionContext()).supportsStateBackup)
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info.copy(supportsStateBackup = true), DefinitionsConversionContext())
        assertTrue(RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded, DefinitionsConversionContext()).supportsStateBackup)
        assertEquals(13u, RemoteStoreInfo.supportsStateBackup.index)
    }

    @Test
    fun snapshotCapabilityRoundTripsAndDefaultsOffForOlderServers() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(listOf(SimpleMarykModel)),
            modelIds = listOf(RemoteStoreModelId(1u, SimpleMarykModel.Meta.name)),
            keepAllVersions = true,
            supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false,
            supportsSnapshotVersion = true,
        )
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        assertTrue(RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded, DefinitionsConversionContext()).supportsSnapshotVersion)
        // Field 7 is an additive boolean. Removing it recreates the pre-capability wire format.
        assertContentEquals(byteArrayOf(0x38, 1), encoded.takeLast(2).toByteArray())
        val legacy = RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded.dropLast(2).toByteArray(), DefinitionsConversionContext())
        assertFalse(legacy.supportsSnapshotVersion)
        assertTrue(legacy.keepAllVersions)
    }

    @Test
    fun atomicSupportRequiresLimitMetadataAndDefaultsOff() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(listOf(SimpleMarykModel)),
            modelIds = listOf(RemoteStoreModelId(1u, SimpleMarykModel.Meta.name)),
            keepAllVersions = true, supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false, supportsSnapshotVersion = true,
        )
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        val unsupported = RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded, DefinitionsConversionContext())
        assertFalse(unsupported.supportsAtomicRequests)
        assertNull(unsupported.atomicCapabilities)
        assertTrue(unsupported.supportsSnapshotVersion)
        // Advertising field 8 without field 9 is an invalid atomic capability report.
        assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded + byteArrayOf(0x40, 1), DefinitionsConversionContext())
        }
    }

    @Test
    fun atomicLimitsRoundTrip() {
        val limits = AtomicCapabilities(maxWorkBytes = 4_194_304u)
        fun info(capabilities: AtomicCapabilities) = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(listOf(SimpleMarykModel)),
            modelIds = listOf(RemoteStoreModelId(1u, SimpleMarykModel.Meta.name)),
            keepAllVersions = true, supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false, supportsAtomicRequests = true,
            atomicCapabilities = capabilities,
        )
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info(limits), DefinitionsConversionContext())
        assertEquals(limits, RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, encoded, DefinitionsConversionContext()).atomicCapabilities)
    }

    @Test
    fun lengthPrefixRejectsNegativeLength() {
        val exception = assertFailsWith<IllegalArgumentException> {
            RemoteStoreCodec.lengthPrefix(-1)
        }
        assertTrue(exception.message?.contains("negative") == true)
    }

    @Test
    fun readLengthPrefixRejectsNegativeOffset() {
        assertNull(RemoteStoreCodec.readLengthPrefix(byteArrayOf(0, 0, 0, 1), -1))
    }

    @Test
    fun readLengthPrefixRejectsOverflowOffset() {
        assertNull(RemoteStoreCodec.readLengthPrefix(byteArrayOf(0, 0, 0, 1), Int.MAX_VALUE))
    }

    @Test
    fun decodeRejectsTrailingBytes() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(emptyList()),
            modelIds = emptyList(),
            keepAllVersions = true,
            supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false,
        )
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        val withTrailing = encoded + byteArrayOf(0x01)

        val exception = assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, withTrailing, DefinitionsConversionContext())
        }
        assertTrue(exception.message?.contains("trailing bytes") == true)
    }

    @Test
    fun decodeReadsOnlyTheSelectedFrame() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(emptyList()),
            modelIds = emptyList(),
            keepAllVersions = true,
            supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false,
        )
        val encoded = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        val framed = byteArrayOf(0xFF.toByte()) + encoded + byteArrayOf(0xFF.toByte())
        val decoded = RemoteStoreCodec.decode(
            RemoteStoreInfo.Serializer, framed, DefinitionsConversionContext(), offset = 1, length = encoded.size,
        )
        assertTrue(decoded.keepAllVersions)
        assertEquals(emptyList(), decoded.modelIds)
        assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, framed, DefinitionsConversionContext(), 1, encoded.size + 1)
        }
        // A length-delimited field declares two bytes but has only one inside its frame.
        // The remaining byte in the backing array must not be available to the decoder.
        assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.decode(
                RemoteStoreInfo.Serializer, byteArrayOf(0, 0x0A, 2, 0x08, 0), DefinitionsConversionContext(), 1, 3,
            )
        }
    }

    @Test
    fun rangedDecodeRejectsInvalidBoundsAndOverreads() {
        val bytes = byteArrayOf(1, 2, 3)
        for ((offset, length) in listOf(-1 to 1, 4 to 0, 1 to -1, 1 to Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> {
                RemoteStoreCodec.decode(FatalReadSerializer, bytes, null, offset, length)
            }
        }
        var consumed = 0
        val serializer = object : ThrowingSerializer() {
            override fun readProtoBuf(length: Int, reader: () -> Byte, context: IsPropertyContext?): ObjectValues<Any, IsObjectDataModel<Any>> {
                repeat(length + 1) {
                    val _ = reader()
                    consumed++
                }
                error("Reading past a frame must fail")
            }
        }
        assertFailsWith<IllegalStateException> { RemoteStoreCodec.decode(serializer, bytes, null, 1, 1) }
        assertEquals(1, consumed)
        assertFailsWith<OutOfMemoryError> { RemoteStoreCodec.decode(FatalReadSerializer, bytes, null, 1, 1) }
        assertFailsWith<CancellationException> { RemoteStoreCodec.decode(CancellingReadSerializer, bytes, null, 1, 1) }
    }

    @Test
    fun encodeRejectsPayloadAboveMaxBeforeAllocation() {
        val info = RemoteStoreInfo(
            definitions = RemoteDataStore.collectDefinitions(emptyList()),
            modelIds = emptyList(),
            keepAllVersions = true,
            supportsFuzzyQualifierFiltering = false,
            supportsSubReferenceFiltering = false,
        )

        val raw = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
        for (framed in listOf(false, true)) {
            val exception = assertFailsWith<RemotePayloadLimitExceeded> {
                RemoteStoreCodec.encode(
                    RemoteStoreInfo.Serializer, info, DefinitionsConversionContext(), maxBytes = raw.size - 1, framed = framed,
                )
            }
            assertTrue(exception.message?.contains("exceeds max size") == true)
        }
        assertContentEquals(
            RemoteStoreCodec.lengthPrefix(raw.size) + raw,
            RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext(), maxBytes = raw.size, framed = true),
        )
    }

    @Test
    fun encodeRejectsNegativeCalculatedLengthBeforeAllocation() {
        val exception = assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.encode(NegativeLengthSerializer, Any(), null)
        }

        assertTrue(exception.message?.contains("negative") == true)
    }

    @Test
    fun framedEncodeRejectsLengthThatWouldOverflowTheAllocation() {
        val serializer = object : ThrowingSerializer() {
            override fun calculateObjectProtoBufLength(dataObject: Any, cacher: WriteCacheWriter, context: IsPropertyContext?) =
                Int.MAX_VALUE
        }

        assertFailsWith<RemotePayloadLimitExceeded> {
            RemoteStoreCodec.encode(serializer, Any(), null, framed = true)
        }
    }

    @Test
    fun encodeRejectsWritesPastCalculatedLength() {
        val exception = assertFailsWith<IllegalStateException> {
            RemoteStoreCodec.encode(OverwritingSerializer, Any(), null)
        }

        assertTrue(exception.message?.contains("attempted to write past") == true)
    }

    @Test
    fun decodeDoesNotWrapFatalErrors() {
        assertFailsWith<OutOfMemoryError> {
            RemoteStoreCodec.decode(FatalReadSerializer, byteArrayOf(1), null)
        }
    }

    @Test
    fun decodeDoesNotWrapCancellation() {
        assertFailsWith<CancellationException> {
            RemoteStoreCodec.decode(CancellingReadSerializer, byteArrayOf(1), null)
        }
    }

    @Test
    fun readLengthPrefixDecodesBigEndian() {
        val result = RemoteStoreCodec.readLengthPrefix(byteArrayOf(0x00, 0x00, 0x01, 0x00), 0)
        assertEquals(256, result?.length)
        assertEquals(4, result?.nextOffset)
    }

    @Test
    fun remoteStoreInfoPreservesLegacyFieldNumbers() {
        assertEquals(3u, RemoteStoreInfo.keepAllVersions.index)
        assertEquals(4u, RemoteStoreInfo.supportsFuzzyQualifierFiltering.index)
        assertEquals(5u, RemoteStoreInfo.supportsSubReferenceFiltering.index)
        assertEquals(6u, RemoteStoreInfo.keepUpdateHistoryIndex.index)
        assertEquals(7u, RemoteStoreInfo.supportsSnapshotVersion.index)
    }
}

private object BooleanPayloadFields : DataModel<BooleanPayloadFields>({ DataModelDefinition(name = "SharedPayload") }) {
    val value by boolean(1u)
}

private object EquivalentBooleanPayloadFields :
    DataModel<EquivalentBooleanPayloadFields>({ DataModelDefinition(name = "SharedPayload") }) {
    val value by boolean(1u)
}

private object NumericPayloadFields : DataModel<NumericPayloadFields>({ DataModelDefinition(name = "SharedPayload") }) {
    val value by number(1u, type = UInt32)
}

private object BooleanPayload : RootDataModel<BooleanPayload>() {
    val payload by embed(1u, dataModel = { BooleanPayloadFields })
}

private object EquivalentBooleanPayload : RootDataModel<EquivalentBooleanPayload>() {
    val payload by embed(1u, dataModel = { EquivalentBooleanPayloadFields })
}

private object NumericPayload : RootDataModel<NumericPayload>() {
    val payload by embed(1u, dataModel = { NumericPayloadFields })
}

private object NegativeLengthSerializer : ThrowingSerializer() {
    override fun calculateObjectProtoBufLength(dataObject: Any, cacher: WriteCacheWriter, context: IsPropertyContext?) = -1
}

private object OverwritingSerializer : ThrowingSerializer() {
    override fun calculateObjectProtoBufLength(dataObject: Any, cacher: WriteCacheWriter, context: IsPropertyContext?) = 0

    override fun writeObjectProtoBuf(
        dataObject: Any,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?,
    ) {
        writer(1)
    }
}

private object FatalReadSerializer : ThrowingSerializer() {
    override fun readProtoBuf(length: Int, reader: () -> Byte, context: IsPropertyContext?): ObjectValues<Any, IsObjectDataModel<Any>> {
        throw OutOfMemoryError("fatal")
    }
}

private object CancellingReadSerializer : ThrowingSerializer() {
    override fun readProtoBuf(length: Int, reader: () -> Byte, context: IsPropertyContext?): ObjectValues<Any, IsObjectDataModel<Any>> {
        throw CancellationException("cancelled")
    }
}

private abstract class ThrowingSerializer : IsObjectDataModelSerializer<Any, IsObjectDataModel<Any>, IsPropertyContext, IsPropertyContext> {
    override fun writeObjectAsJson(
        obj: Any,
        writer: IsJsonLikeWriter,
        context: IsPropertyContext?,
        skip: List<IsDefinitionWrapper<*, *, *, Any>>?,
    ) = throw UnsupportedOperationException()

    override fun calculateObjectProtoBufLength(dataObject: Any, cacher: WriteCacheWriter, context: IsPropertyContext?): Int =
        throw UnsupportedOperationException()

    override fun writeObjectProtoBuf(
        dataObject: Any,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?,
    ): Unit = throw UnsupportedOperationException()

    override fun transformContext(context: IsPropertyContext?): IsPropertyContext? = context

    override fun getValueWithDefinition(
        definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, Any>,
        obj: Any,
        context: IsPropertyContext?,
    ): Any? = throw UnsupportedOperationException()

    override fun calculateProtoBufLength(
        values: ObjectValues<Any, IsObjectDataModel<Any>>,
        cacher: WriteCacheWriter,
        context: IsPropertyContext?,
    ): Int = throw UnsupportedOperationException()

    override fun writeProtoBuf(
        values: ObjectValues<Any, IsObjectDataModel<Any>>,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?,
    ) = throw UnsupportedOperationException()

    override fun readProtoBuf(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?,
    ): ObjectValues<Any, IsObjectDataModel<Any>> = throw UnsupportedOperationException()

    override fun writeJson(
        values: ObjectValues<Any, IsObjectDataModel<Any>>,
        context: IsPropertyContext?,
        pretty: Boolean,
    ): String = throw UnsupportedOperationException()

    override fun writeJson(
        values: ObjectValues<Any, IsObjectDataModel<Any>>,
        writer: IsJsonLikeWriter,
        context: IsPropertyContext?,
    ) = throw UnsupportedOperationException()

    override fun readJson(json: String, context: IsPropertyContext?): ObjectValues<Any, IsObjectDataModel<Any>> =
        throw UnsupportedOperationException()

    override fun readJson(reader: IsJsonLikeReader, context: IsPropertyContext?): ObjectValues<Any, IsObjectDataModel<Any>> =
        throw UnsupportedOperationException()
}
