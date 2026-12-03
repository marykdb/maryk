package maryk.core.properties.definitions

import maryk.core.query.writesMigrationSchemaIdentity
import maryk.lib.extensions.compare.compareTo
import maryk.core.models.migration.writesReleasedTransportForFingerprint

import maryk.core.definitions.MarykPrimitive
import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.exceptions.NotEnoughItemsException
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.TooManyItemsException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.createValidationUmbrellaException
import maryk.core.properties.references.CanContainMapItemReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.MapAnyValueReference
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.MapValueReference
import maryk.core.protobuf.ProtoBuf
import maryk.core.query.RequestContext
import maryk.core.protobuf.BoundedProtoBufReader
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.protobuf.addProtoByteLength
import maryk.core.protobuf.reserveLength
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.json.JsonToken.EndObject
import maryk.json.JsonToken.FieldName
import maryk.json.JsonToken.StartObject
import maryk.lib.exceptions.ParseException
import maryk.yaml.YamlWriter

/** Interface for a Map definition with key [K], value [V] and context [CX] */
interface IsMapDefinition<K : Any, V : Any, CX : IsPropertyContext> :
    IsSubDefinition<Map<K, V>, CX>,
    IsChangeableValueDefinition<Map<K, V>, CX>,
    HasSizeDefinition {
    val keyDefinition: IsSimpleValueDefinition<K, CX>
    val valueDefinition: IsSubDefinition<V, CX>

    /** Get a reference to a specific map [key] on [parentMap] */
    fun keyRef(key: K, parentMap: CanContainMapItemReference<*, *, *>?) =
        MapKeyReference(key, this, parentMap)

    /** Get a reference to a specific map value on [parentMap] by [key] */
    fun valueRef(key: K, parentMap: CanContainMapItemReference<*, *, *>?) =
        MapValueReference(key, this, parentMap)

    /** Get a reference to any map value on [parentMap] */
    fun anyValueRef(parentMap: CanContainMapItemReference<*, *, *>?) =
        MapAnyValueReference(this, parentMap)

    /** Get a reference to any map key on [parentMap] */
    fun anyKeyRef(parentMap: CanContainMapItemReference<*, *, *>?) =
        MapAnyKeyReference(this, parentMap)

    override fun getEmbeddedByName(name: String): IsDefinitionWrapper<*, *, *, *>? = null
    override fun getEmbeddedByIndex(index: UInt): IsDefinitionWrapper<*, *, *, *>? = null

    override fun validateWithRef(
        previousValue: Map<K, V>?,
        newValue: Map<K, V>?,
        refGetter: () -> IsPropertyReference<Map<K, V>, IsPropertyDefinition<Map<K, V>>, *>?
    ) {
        super<IsSubDefinition>.validateWithRef(previousValue, newValue, refGetter)

        if (newValue != null) {
            val mapSize = newValue.size.toUInt()
            validateSize(mapSize, refGetter)

            createValidationUmbrellaException(refGetter) { addException ->
                for ((key, value) in newValue) {
                    try {
                        this.keyDefinition.validateWithRef(null, key) {
                            this.keyRef(key, refGetter() as CanContainMapItemReference<*, *, *>?)
                        }
                    } catch (e: ValidationException) {
                        addException(e)
                    }
                    try {
                        this.valueDefinition.validateWithRef(null, value) {
                            this.valueRef(key, refGetter() as CanContainMapItemReference<*, *, *>?)
                        }
                    } catch (e: ValidationException) {
                        addException(e)
                    }
                }
            }
            try {
                validateCollectionStorageIdentities(newValue)
            } catch (error: ParseException) {
                throw InvalidValueException(refGetter(), error.message ?: "Collection storage identities collide")
            }
        }
    }

    /** Validates [mapSize] and throws exception pointing to reference of [refGetter] if it fails */
    fun validateSize(
        mapSize: UInt,
        refGetter: () -> IsPropertyReference<Map<K, V>, IsPropertyDefinition<Map<K, V>>, *>?
    ) {
        if (isSizeToSmall(mapSize)) {
            throw NotEnoughItemsException(refGetter(), mapSize, this.minSize!!)
        }
        if (isSizeToBig(mapSize)) {
            throw TooManyItemsException(refGetter(), mapSize, this.maxSize!!)
        }
    }

    override fun writeJsonValue(value: Map<K, V>, writer: IsJsonLikeWriter, context: CX?) {
        validateCollectionStorageIdentities(value, context)
        writer.writeStartObject()
        value.forEach { (k, v) ->
            val name = keyDefinition.asString(k, context)
            if (writer is YamlWriter && k is String) writer.writeStringFieldName(name)
            else writer.writeFieldName(name)
            valueDefinition.writeJsonValue(v, writer, context)
        }
        writer.writeEndObject()
    }

    override fun readJson(reader: IsJsonLikeReader, context: CX?): Map<K, V> {
        if (reader.currentToken !is StartObject) {
            throw ParseException("JSON value should be an Object")
        }
        val map: MutableMap<K, V> = mutableMapOf()

        while (reader.nextToken() !== EndObject) {
            reader.currentToken.apply {
                if (this is FieldName) {
                    val key = this.value?.let {
                        keyDefinition.fromString(it, context)
                    } ?: throw ParseException("Map key cannot be null")
                    if (context is RequestContext && context.requireKnownJsonFields && key in map) {
                        throw ParseException("Duplicate value for map key `$key`")
                    }

                    reader.nextToken()
                    map[key] = valueDefinition.readJson(reader, context)
                } else {
                    throw ParseException("JSON value should be an Object Field but was ${this.name}")
                }
            }
        }
        return map
    }

    private fun canonicalMigrationEntries(value: Map<K, V>, context: CX?): Iterable<Map.Entry<K, V>> =
        if (context.writesMigrationSchemaIdentity()) {
            value.entries.map { it to keyDefinition.toTransportByteArray(it.key, context) }
                .sortedWith { first, second -> first.second.compareTo(second.second) }
                .map { it.first }
        } else value.entries

    override fun calculateTransportByteLengthWithKey(
        index: Int,
        value: Map<K, V>,
        cacher: WriteCacheWriter,
        context: CX?
    ): Int {
        validateCollectionStorageIdentities(value, context)
        var totalByteLength = 0
        for ((key, item) in canonicalMigrationEntries(value, context)) {
            totalByteLength = totalByteLength.addProtoByteLength(ProtoBuf.calculateKeyLength(index.toUInt()))

            // Cache length for length delimiter
            val container = cacher.reserveLength()

            var fieldLength = 0
            fieldLength = fieldLength.addProtoByteLength(
                keyDefinition.calculateTransportByteLengthWithKey(1, key, cacher, context)
            )
            fieldLength = fieldLength.addProtoByteLength(
                if (!context.writesReleasedTransportForFingerprint() && valueDefinition.needsEmptyCollectionMarker(item, context)) {
                    ProtoBuf.calculateKeyLength(EMPTY_COLLECTION_TAG_OFFSET + 2u) + 1
                } else valueDefinition.calculateTransportByteLengthWithKey(2, item, cacher, context)
            )
            container?.length = fieldLength // set length for value
            fieldLength = fieldLength.addProtoByteLength(fieldLength.calculateVarByteLength()) // Add field length for length delimiter

            totalByteLength = totalByteLength.addProtoByteLength(fieldLength)
        }
        return totalByteLength
    }

    override fun writeTransportBytesWithKey(
        index: Int,
        value: Map<K, V>,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: CX?
    ) {
        validateCollectionStorageIdentities(value, context)
        for ((key, item) in canonicalMigrationEntries(value, context)) {
            ProtoBuf.writeKey(index.toUInt(), LENGTH_DELIMITED, writer)
            cacheGetter.nextLengthFromCache().writeVarBytes(writer)
            keyDefinition.writeTransportBytesWithKey(1, key, cacheGetter, writer, context)
            if (!context.writesReleasedTransportForFingerprint() && valueDefinition.needsEmptyCollectionMarker(item, context)) {
                ProtoBuf.writeKey(EMPTY_COLLECTION_TAG_OFFSET + 2u, LENGTH_DELIMITED, writer)
                writer(0)
            } else valueDefinition.writeTransportBytesWithKey(2, item, cacheGetter, writer, context)
        }
    }

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: CX?,
        earlierValue: Map<K, V>?
    ): Map<K, V> {
        val countingReader = BoundedProtoBufReader.create(reader, length, "Map entry exceeds declared length")

        if (length <= 0) {
            throw ParseException("Map entry should not be empty")
        }

        val map = earlierValue as MutableMap<K, V>? ?: mutableMapOf()
        val strict = context is RequestContext && context.rejectUnknownProtoBufFields
        var key: K? = null
        var value: V? = null
        var embeddedValue: ObjectValues<Any, *>? = null
        var emptyMarker = false

        while (countingReader.remaining > 0) {
            if (context is RequestContext && context.remainingProtoBufFields != null) context.consumeProtoBufField()
            val entryField = ProtoBuf.readKey(countingReader.read)
            when (entryField.tag) {
                1u -> {
                    if (strict && key != null) throw ParseException("Map entry contains multiple keys")
                    if (!keyDefinition.acceptsProtoBufWireType(entryField.wireType, context)) {
                        throw ParseException("Map key wire type does not match definition")
                    }
                    val keyLength = ProtoBuf.getLength(entryField.wireType, countingReader.read)
                    if (keyLength > countingReader.remaining) {
                        throw ParseException("Map key exceeds declared length")
                    }
                    key = keyDefinition.readTransportBytes(
                        keyLength,
                        countingReader.read,
                        context
                    )
                }
                2u -> {
                    if (emptyMarker) throw ParseException("Empty map value marker conflicts with another value")
                    if (strict && value != null && valueDefinition.isScalarProtoBufAssignment()) {
                        throw ParseException("Map entry contains multiple scalar values")
                    }
                    if (!valueDefinition.acceptsProtoBufWireType(entryField.wireType, context)) {
                        throw ParseException("Map value wire type does not match definition")
                    }
                    val valueLength = ProtoBuf.getLength(entryField.wireType, countingReader.read)
                    if (valueLength > countingReader.remaining) {
                        throw ParseException("Map value exceeds declared length")
                    }
                    if (valueDefinition is IsEmbeddedObjectDefinition<*, *, *, *>) {
                        @Suppress("UNCHECKED_CAST")
                        embeddedValue = (valueDefinition as IsEmbeddedObjectDefinition<Any, *, CX, *>).readTransportBytesToValues(
                            valueLength, countingReader.read, context, embeddedValue,
                        )
                    } else {
                        value = valueDefinition.readTransportBytes(valueLength, countingReader.read, context, value)
                    }
                }
                EMPTY_COLLECTION_TAG_OFFSET + 2u -> {
                    val empty = valueDefinition.emptyTransportCollection(context)
                        ?: throw ParseException("Empty map value marker does not match a collection definition")
                    if (entryField.wireType != LENGTH_DELIMITED || ProtoBuf.getLength(entryField.wireType, countingReader.read) != 0) {
                        throw ParseException("Empty map value marker must have zero length")
                    }
                    if (value != null) throw ParseException("Empty map value marker conflicts with another value")
                    @Suppress("UNCHECKED_CAST")
                    value = empty as V
                    emptyMarker = true
                }
                else -> {
                    if (strict) {
                        throw ParseException("Unknown map entry field ${entryField.tag} cannot be decoded without data loss")
                    }
                    ProtoBuf.skipField(entryField, countingReader.read)
                }
            }
        }

        if (countingReader.remaining != 0) {
            throw ParseException("Map entry did not match declared length")
        }

        @Suppress("UNCHECKED_CAST")
        val completedValue = embeddedValue?.toDataObject() as V? ?: value
            ?: valueDefinition.emptyTransportCollection(context) as V?
        val completedKey = key ?: throw ParseException("Map entry is missing a key")
        if (strict && completedKey in map) throw ParseException("Duplicate value for map key `$completedKey`")
        map[completedKey] = completedValue ?: throw ParseException("Map entry is missing a value")
        if (context is RequestContext && context.remainingProtoBufFields != null &&
            maxSize != null && map.size.toUInt() > maxSize!!
        ) throw ParseException("ProtoBuf map exceeds declared maximum size")

        return map
    }

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?,
    ): Boolean {
        var compatible = super<IsSubDefinition>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)

        if (definition is IsMapDefinition<*, *, *>) {
            compatible = isCompatible(definition, addIncompatibilityReason) && compatible

            compatible = keyDefinition.compatibleWith(definition.keyDefinition, checkedDataModelNames) { addIncompatibilityReason?.invoke("Key: $it") } && compatible
            compatible = valueDefinition.compatibleWith(definition.valueDefinition, checkedDataModelNames) { addIncompatibilityReason?.invoke("Value: $it") } && compatible
        }

        return compatible
    }

    override fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>) {
        keyDefinition.getAllDependencies(dependencySet)
        valueDefinition.getAllDependencies(dependencySet)
    }
}
