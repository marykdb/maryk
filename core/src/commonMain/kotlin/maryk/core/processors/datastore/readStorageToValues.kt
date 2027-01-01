package maryk.core.processors.datastore

import maryk.core.exceptions.DefNotFoundException
import maryk.core.exceptions.StorageException
import maryk.core.exceptions.TypeException
import maryk.core.extensions.bytes.initUInt
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsSubDefinition
import maryk.core.properties.enum.IndexedEnum
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.IsPropRefGraph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.graph.matchesSelection
import maryk.core.properties.references.CanContainListItemReference
import maryk.core.properties.references.CanContainMapItemReference
import maryk.core.properties.references.CanContainSetItemReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.references.TypedPropertyReference
import maryk.core.properties.references.ListReference
import maryk.core.properties.references.ObjectDeleteReference
import maryk.core.properties.references.ReferenceType
import maryk.core.properties.references.ReferenceType.DELETE
import maryk.core.properties.references.ReferenceType.EMBED
import maryk.core.properties.references.ReferenceType.LIST
import maryk.core.properties.references.ReferenceType.MAP
import maryk.core.properties.references.ReferenceType.SET
import maryk.core.properties.references.ReferenceType.TYPE
import maryk.core.properties.references.toIntOrNull
import maryk.core.properties.references.ReferenceType.VALUE
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.references.decodeStorageIndex
import maryk.core.properties.types.TypedValue
import maryk.core.values.MutableValueItems
import maryk.core.values.ValueItem
import maryk.core.values.Values
import maryk.lib.exceptions.ParseException

typealias ValueReader = (StorageTypeEnum<IsPropertyDefinition<out Any>>, IsPropertyReferenceForCache<*, *>) -> Any?
private typealias AddToValues = (UInt, Any) -> Unit
private typealias AddValue = (Any) -> Unit

/**
 * Convert storage bytes to values.
 * [getQualifier] gets a qualifier until none is available and returns null
 * [processValue] processes the storage value with given type and definition
 */
fun <DM : IsRootDataModel> DM.readStorageToValues(
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    select: RootPropRefGraph<DM>?,
    processValue: ValueReader
): Values<DM> = readStorageToValues(getQualifier, select, qualifierCount = 0, processValue)

/** Allows list preallocation against the qualified rows already present in an owned snapshot. */
fun <DM : IsRootDataModel> DM.readStorageToValues(
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    select: RootPropRefGraph<DM>?,
    qualifierCount: Int,
    processValue: ValueReader,
): Values<DM> {
    // Used to collect all found ValueItems
    val mutableValuesItems = MutableValueItems()

    // Adds valueItems to collection
    val valueAdder: AddToValues = { index, value ->
        mutableValuesItems += ValueItem(index, value)
    }

    var counts: MutableList<Pair<IsPropertyReference<*, *, *>, Int>>? = null
    val readValue: ValueReader = if (select?.properties?.isEmpty() == true) processValue else { type, reference ->
        processValue(type, reference).also { value ->
            if (value is Int && (type == ListSize || type == SetSize || type == MapSize)) {
                val collection = reference as IsPropertyReference<*, *, *>
                if (select == null || matchesSelection(select.properties, collection.unwrap(), wholeValue = true)) {
                    val expected = counts ?: mutableListOf<Pair<IsPropertyReference<*, *, *>, Int>>().also { counts = it }
                    expected += collection to value
                }
            }
        }
    }
    val capacityAwareReader = StorageValueReader(readValue, qualifierCount)
    processQualifiers(getQualifier) { qualifierReader, qualifierLength, addToCache ->
        // Otherwise, try to get a new qualifier processor from DataModel
        this.readQualifier(qualifierReader, qualifierLength, 0, select, null, valueAdder, capacityAwareReader, addToCache)
    }

    return Values(this, mutableValuesItems).also { values ->
        counts?.forEach { (reference, expected) ->
            val actual = when (val collection = values[reference]) {
                is Collection<*> -> collection.size
                is Map<*, *> -> collection.size
                else -> null
            }
            if (actual != expected) {
                throw StorageException("Stored collection ${reference.completeName} has $actual members, expected $expected")
            }
        }
    }
}

private fun Int.collectionCapacity(): Int {
    if (this < 0) throw StorageException("Stored collection has a negative count")
    return minOf(this, 1024)
}

private class StorageValueReader(private val read: ValueReader, rowCount: Int = 0) {
    private var remaining = rowCount.coerceIn(0, 65_536)

    operator fun invoke(type: StorageTypeEnum<IsPropertyDefinition<out Any>>, reference: IsPropertyReferenceForCache<*, *>): Any? =
        read(type, reference)

    fun listCapacity(count: Int): Int {
        val ordinary = count.collectionCapacity()
        val capacity = maxOf(ordinary, minOf(count, remaining))
        remaining = maxOf(0, remaining - capacity)
        return capacity
    }
}

/** Preserve the original root-list overload for existing binary callers. */
fun <T : Any> readStorageToList(
    reference: ListReference<T, *>,
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    processValue: ValueReader,
): MutableList<T>? {
    val genericReference: TypedPropertyReference<out List<T>> = reference
    return readStorageToList(genericReference, getQualifier, processValue)
}

/** Read a complete list subtree through a property, map value or active typed case. */
fun <T : Any> readStorageToList(
    reference: TypedPropertyReference<out List<T>>,
    getQualifier: (((Int) -> Byte, Int) -> Unit) -> Boolean,
    processValue: ValueReader,
): MutableList<T>? {
    val definition = reference.propertyDefinition.let { if (it is IsDefinitionWrapper<*, *, *, *>) it.definition else it }
    if (definition !is IsListDefinition<*, *>) throw TypeException("Expected a list definition for $reference")
    val prefix = reference.toStorageByteArray()
    var list: MutableList<T>? = null
    var count: Int? = null
    var first = true
    val readValue = StorageValueReader({ type, ref ->
        processValue(type, ref).also { if (type == ListSize && ref == reference) count = it as Int? }
    })
    processQualifiers(getQualifier) { reader, length, addToCache ->
        if (first) {
            if (length != prefix.size || prefix.indices.any { reader(it) != prefix[it] }) {
                throw StorageException("Stored list is missing its count")
            }
            first = false
        }
        readQualifierOfType(reader, length, prefix.size, 0, definition,
            0u, LIST, null, reference, { _, value ->
                @Suppress("UNCHECKED_CAST")
                list = value as MutableList<T>
            }, readValue, addToCache)
    }
    if (count != null && (count!! < 0 || list?.size != count)) {
        throw StorageException("Stored list has a missing item")
    }
    return list
}

/**
 * Read specific [qualifierReader] from [offset].
 * [addValueToOutput] is used to add values to output
 * [readValueFromStorage] is used to fetch actual value from storage layer
 * [addToCache] is used to add a sub reader to cache, so it does not need to reprocess the qualifier from start
 */
private fun <DM : IsValuesDataModel> DM.readQualifier(
    qualifierReader: (Int) -> Byte,
    qualifierLength: Int,
    offset: Int,
    select: IsPropRefGraph<*>?,
    parentReference: IsPropertyReference<*, *, *>?,
    addValueToOutput: AddToValues,
    readValueFromStorage: StorageValueReader,
    addToCache: CacheProcessor
) {
    var currentOffset = offset

    decodeStorageIndex({ qualifierReader(currentOffset++) }) { index, refStoreType ->
        when (refStoreType) {
            DELETE -> {
                if (qualifierLength == 1) {
                    readValueFromStorage(ObjectDelete, ObjectDeleteReference)
                } else Unit
            }
            else -> {
                val definition = this[index]
                if (definition == null) {
                    if (index in Meta.reservedIndices.orEmpty()) return@decodeStorageIndex
                    throw DefNotFoundException("No definition for $index in $this at $index")
                }

                val ref = definition.ref(parentReference)

                if (select?.contains(ref) == false) {
                    // The decoded property header is common to all its child qualifiers.
                    if (refStoreType == LIST || refStoreType == MAP || refStoreType == SET || refStoreType == EMBED) {
                        addToCache(currentOffset - 1) { _, _ -> }
                    }
                    null
                } else {
                    readQualifierOfType(
                        qualifierReader,
                        qualifierLength,
                        currentOffset,
                        offset,
                        definition.definition,
                        index,
                        refStoreType,
                        select,
                        ref,
                        addValueToOutput,
                        readValueFromStorage,
                        addToCache
                    )
                }
            }
        }
    }
}

/** Read qualifier from [qualifierReader] at [currentOffset] with [definition] into a value */
private fun readQualifierOfType(
    qualifierReader: (Int) -> Byte,
    qualifierLength: Int,
    currentOffset: Int,
    partOffset: Int,
    definition: IsPropertyDefinition<out Any>,
    index: UInt,
    refStoreType: ReferenceType,
    select: IsPropRefGraph<*>?,
    reference: IsPropertyReference<*, *, *>,
    addValueToOutput: AddToValues,
    readValueFromStorage: StorageValueReader,
    addToCache: CacheProcessor,
    hasCollectionParent: Boolean = false,
): Unit? {
    var offset = currentOffset
    val isAtEnd = qualifierLength <= offset

    fun addCollectionItem(itemIndex: UInt, value: Any) {
        if (!hasCollectionParent) {
            throw StorageException("Stored collection ${reference.completeName} has an item without its count")
        }
        addValueToOutput(itemIndex, value)
    }

    return when (refStoreType) {
        DELETE -> {
            // skip
        }
        VALUE -> {
            val valueAdder: AddValue = { addValueToOutput(index, it) }

            if (isAtEnd) {
                @Suppress("UNCHECKED_CAST")
                when (val value = readValueFromStorage(Value, reference)) {
                    null -> // Ensure that next potential embedded values will not be read because is deleted
                        addToCache(currentOffset - 1) { _, _ ->
                            // Ignore reading and return
                        }
                    is TypeEnum<Any> -> readTypedValue(
                        qualifierReader = qualifierReader,
                        qualifierLength = qualifierLength,
                        offset = offset,
                        readValueFromStorage = readValueFromStorage,
                        valueDefinition = definition as IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>,
                        select = select,
                        parentReference = reference,
                        addToCache = addToCache,
                        addValueToOutput = valueAdder,
                    )
                    is TypedValue<TypeEnum<Any>, Any> -> readTypedValue(
                        qualifierReader = qualifierReader,
                        qualifierLength = qualifierLength,
                        offset = offset,
                        readValueFromStorage = readValueFromStorage,
                        valueDefinition = definition as IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>,
                        select = select,
                        parentReference = reference,
                        addToCache = addToCache,
                        addValueToOutput = valueAdder
                    )
                    else -> valueAdder(value)
                }
            } else {
                throw ParseException("Only allowed complex value qualifier is for multi type and that is handled through a cached reader")
            }
        }
        EMBED -> {
            val valueAdder: AddValue = { addValueToOutput(index, it) }

            if (isAtEnd) {
                val embedValue = readValueFromStorage(Embed, reference)
                if (embedValue == null) {
                    // Ensure that next embedded values will not be read
                    addToCache(currentOffset - 1) { _, _ ->
                        // Ignore reading and return
                    }
                } else {
                    val embeddedDefinition = definition as? IsEmbeddedValuesDefinition<*, *>
                        ?: throw TypeException("Only embedded definitions can have an existence qualifier. Not $definition")
                    readEmbeddedValues(
                        offset, readValueFromStorage,
                        embeddedDefinition, reference, select, addToCache, valueAdder,
                    )
                }
            } else {
                throw missingEmbeddedMarker(reference)
            }
        }
        LIST -> {
            if (isAtEnd) {
                // If at the end it means that this is a list size
                val listSize = readValueFromStorage(ListSize, reference) as? Int

                if (listSize != null) {
                    // If not null we can create an empty list of listSize
                    val list = ArrayList<Any>(readValueFromStorage.listCapacity(listSize))
                    val listValueAdder: AddToValues = { i, value ->
                        val listIndex = i.toIntOrNull()
                            ?: throw StorageException("List index $i is outside supported range")
                        if (listIndex >= listSize || listIndex > list.size) {
                            throw StorageException("Stored list ${reference.completeName} has an invalid item index $listIndex")
                        }
                        if (listIndex < list.size) list[listIndex] = value else list.add(value)
                    }

                    // Add value processor to cache starting after list item
                    addToCache(currentOffset - 1) { qr, l ->
                        readQualifierOfType(qr, l, currentOffset, partOffset, definition, index, refStoreType, select, reference, listValueAdder, readValueFromStorage, addToCache, hasCollectionParent = true)
                    }

                    addValueToOutput(index, list)
                } else {
                    // Ensure that next list values will not be read
                    addToCache(currentOffset - 1) { _, _ ->
                        // Ignore reading and return
                    }
                }
            } else {
                @Suppress("UNCHECKED_CAST")
                val listDefinition = definition as IsListDefinition<Any, IsPropertyContext>
                val listReference = reference as CanContainListItemReference<*, *, *>

                val listIndex = initUInt({ qualifierReader(offset++) })
                val itemReference = listDefinition.itemRef(listIndex, listReference)

                val valueDefinition = listDefinition.valueDefinition
                val itemAdder: AddValue = { addCollectionItem(listIndex, it) }
                when {
                    valueDefinition is IsMultiTypeDefinition<*, *, *> || qualifierLength > offset ->
                        readComplexWithSubDefinition(
                            qualifierReader, qualifierLength, offset, readValueFromStorage,
                            listDefinition, valueDefinition, select, itemReference, addToCache, itemAdder,
                        )
                    else -> {
                        val value = readValueFromStorage(Value, itemReference)
                        when {
                            value == null -> addToCache(offset - 1) { _, _ -> }
                            valueDefinition is IsEmbeddedValuesDefinition<*, *> -> readEmbeddedValues(
                                offset, readValueFromStorage,
                                valueDefinition, itemReference, select, addToCache, itemAdder,
                            )
                            else -> itemAdder(value)
                        }
                    }
                }
            }
        }
        SET -> {
            if (isAtEnd) {
                // If at the end it means that this is a set size
                val setSize = readValueFromStorage(SetSize, reference) as Int?

                if (setSize != null) {
                    // If not null we can create a set of setSize
                    val set = LinkedHashSet<Any>(setSize.collectionCapacity())
                    val setValueAdder: AddToValues = { _, value -> set += value }

                    addToCache(currentOffset - 1) { qr, l ->
                        readQualifierOfType(qr, l, currentOffset, partOffset, definition, index, refStoreType, select, reference, setValueAdder, readValueFromStorage, addToCache, hasCollectionParent = true)
                    }

                    addValueToOutput(index, set)
                } else {
                    // Ensure that next set values will not be read
                    addToCache(currentOffset - 1) { _, _ ->
                        // Ignore reading and return
                    }
                }
            } else {
                @Suppress("UNCHECKED_CAST")
                val setDefinition = definition as IsSetDefinition<Any, IsPropertyContext>
                val setReference = reference as CanContainSetItemReference<*, *, *>

                // Read set contents. It is always a simple value for set since it is in the qualifier.
                val valueDefinition =
                    ((definition as IsSetDefinition<*, *>).valueDefinition as IsSimpleValueDefinition<*, *>)
                val setItemLength = readQualifierLength(
                    qualifierReader,
                    qualifierLength,
                    { offset },
                    { offset = it },
                    "set item"
                )
                val key = valueDefinition.readStorageBytes(setItemLength) { qualifierReader(offset++) }

                val setItemReference = setDefinition.itemRef(key, setReference)

                readValueFromStorage(Value, setItemReference)?.let {
                    // Only add to output if value read from storage is not null
                    addCollectionItem(index, key)
                }
            }
        }
        MAP -> {
            if (isAtEnd) {
                // If at the end it means that this is a map count
                val mapSize = readValueFromStorage(MapSize, reference) as Int?

                if (mapSize != null) {
                    // If not null we can create a map of mapSize
                    val map = LinkedHashMap<Any, Any>(mapSize.collectionCapacity())

                    @Suppress("UNCHECKED_CAST")
                    val mapValueAdder: AddToValues = { _, value ->
                        val (k, v) = value as Pair<Any, Any>
                        map[k] = v
                    }

                    // For later map items the above map value adder will be used
                    addToCache(currentOffset - 1) { qr, l ->
                        readQualifierOfType(qr, l, currentOffset, partOffset, definition, index, refStoreType, select, reference, mapValueAdder, readValueFromStorage, addToCache, hasCollectionParent = true)
                    }

                    addValueToOutput(index, map)
                } else {
                    // Ensure that next map values will not be read
                    addToCache(currentOffset - 1) { _, _ ->
                        // Ignore reading and return
                    }
                }
            } else {
                @Suppress("UNCHECKED_CAST")
                val mapDefinition = definition as? IsMapDefinition<Any, Any, IsPropertyContext>
                    ?: throw TypeException("Definition $definition should be a MapDefinition")
                val mapReference = reference as CanContainMapItemReference<*, *, *>
                val keyDefinition = mapDefinition.keyDefinition

                val keySize = readQualifierLength(
                    qualifierReader,
                    qualifierLength,
                    { offset },
                    { offset = it },
                    "map key"
                )
                val key = keyDefinition.readStorageBytes(keySize) { qualifierReader(offset++) }

                // Create map Item adder
                val mapItemAdder: AddValue = { value ->
                    addCollectionItem(index, Pair(key, value))
                }

                val valueReference = mapDefinition.valueRef(key, mapReference)
                if (select?.contains(valueReference) == false) {
                    addToCache(offset - 1) { _, _ -> }
                    return null
                }

                // Begin to read map value
                if (qualifierLength <= offset) {
                    val valueDefinition = mapDefinition.valueDefinition
                    val value = if (valueDefinition is IsMultiTypeDefinition<*, *, *>) {
                        readComplexWithSubDefinition(
                            qualifierReader, qualifierLength, offset, readValueFromStorage,
                            mapDefinition, valueDefinition, select, valueReference, addToCache, mapItemAdder,
                        )
                        return null
                    } else readValueFromStorage(Value, valueReference)

                    when {
                        value == null ->
                            // Ensure that next map values will not be read because they are deleted
                            addToCache(offset - 1) { _, _ ->
                                // Ignore reading and return
                            }
                        valueDefinition is IsEmbeddedValuesDefinition<*, *> -> readEmbeddedValues(
                            offset, readValueFromStorage,
                            valueDefinition, valueReference, select, addToCache, mapItemAdder,
                        )
                        value != Unit -> mapItemAdder(value)
                        else -> null
                    }
                } else {
                    readComplexWithSubDefinition(
                        qualifierReader,
                        qualifierLength,
                        offset,
                        readValueFromStorage,
                        mapDefinition,
                        mapDefinition.valueDefinition,
                        select,
                        valueReference,
                        addToCache,
                        mapItemAdder
                    )
                }
            }
        }
        TYPE -> {
            @Suppress("UNCHECKED_CAST")
            val typedDefinition = definition as? IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>
                ?: throw TypeException("Definition($index) $definition should be a TypedDefinition")

            typedDefinition.readComplexTypedValue(
                index,
                qualifierReader,
                qualifierLength,
                offset,
                readValueFromStorage,
                select,
                reference,
                addToCache
            ) { addValueToOutput(index, it) }
        }
    }
}

/** Read embedded values into Values object */
private fun <DM : IsRootDataModel> readEmbeddedValues(
    offset: Int,
    readValueFromStorage: StorageValueReader,
    definition: IsEmbeddedValuesDefinition<*, *>,
    parentReference: IsPropertyReference<*, *, *>,
    select: IsPropRefGraph<DM>?,
    addToCache: CacheProcessor,
    addValueToOutput: AddValue
) {
    val dataModel = definition.dataModel
    val values = Values(dataModel, MutableValueItems())

    addValueToOutput(values)

    val valuesItemAdder: AddToValues = { i, value ->
        values.add(i, value)
    }

    // If select is Graph then resolve sub graph.
    // Otherwise, it is null or is property itself so needs to be completely selected thus set as null.
    val specificSelect = if (select is IsPropRefGraph<*>) {
        @Suppress("UNCHECKED_CAST")
        select as IsPropRefGraph<IsValuesDataModel>
    } else null

    addToCache(offset - 1) { qr, l ->
        dataModel.readQualifier(
            qr, l,
            offset,
            specificSelect,
            parentReference,
            valuesItemAdder,
            readValueFromStorage,
            addToCache
        )
    }
}

private fun missingEmbeddedMarker(reference: IsPropertyReference<*, *, *>) =
    StorageException("Stored embedded value ${reference.completeName} has a child without its existence marker")

/** Read a typed value */
private fun readTypedValue(
    qualifierReader: (Int) -> Byte,
    qualifierLength: Int,
    offset: Int,
    readValueFromStorage: StorageValueReader,
    valueDefinition: IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>,
    select: IsPropRefGraph<*>?,
    parentReference: IsPropertyReference<*, *, *>,
    addToCache: CacheProcessor,
    addValueToOutput: AddValue,
    typeToCheck: IndexedEnum? = null
) {
    if (qualifierLength <= offset) {
        val value = readValueFromStorage(Value, parentReference)
        if (value == null) {
            // Retained child tombstones cannot establish a deleted typed parent.
            addToCache(offset - 1) { _, _ -> }
        } else {
            // Pass type to check
            addToCache(offset - 1) { qr, ql ->
                readTypedValue(
                    qualifierReader = qr,
                    qualifierLength = ql,
                    offset = offset,
                    readValueFromStorage = readValueFromStorage,
                    valueDefinition = valueDefinition,
                    select = select,
                    parentReference = parentReference,
                    addToCache = addToCache,
                    addValueToOutput = addValueToOutput,
                    typeToCheck = value as? TypeEnum<*> ?: (value as TypedValue<*, *>).type
                )
            }

            addValueToOutput(value)
        }
    } else {
        var qIndex = offset
        decodeStorageIndex({ qualifierReader(qIndex++) }) { typeIndex, _ ->
            typeToCheck?.let {
                // Skip values if type does not check out
                if (typeToCheck.index != typeIndex) {
                    return@decodeStorageIndex
                }
            }

            valueDefinition.readComplexTypedValue(
                typeIndex,
                qualifierReader,
                qualifierLength,
                qIndex,
                readValueFromStorage,
                select,
                parentReference,
                addToCache,
                addValueToOutput
            )
        }
    }
}

/** Read a complex Typed value from qualifier */
private fun IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>.readComplexTypedValue(
    index: UInt,
    qualifierReader: (Int) -> Byte,
    qualifierLength: Int,
    offset: Int,
    readValueFromStorage: StorageValueReader,
    select: IsPropRefGraph<*>?,
    reference: IsPropertyReference<*, *, *>?,
    addToCache: CacheProcessor,
    addValueToOutput: AddValue
) {
    val definition = this.definition(index)
        ?: throw DefNotFoundException("No definition for $index in $this")
    val type = this.typeEnum.resolve(index)
        ?: throw DefNotFoundException("Unknown type $index for $this")
    val typedValueReference = TypedValueReference(type, this, reference as CanHaveComplexChildReference<*, *, *, *>?)

    val addMultiTypeToOutput: AddValue = { addValueToOutput(TypedValue(type, it)) }

    if (qualifierLength <= offset && definition is IsEmbeddedValuesDefinition<*, *>) {
        val value = readValueFromStorage(Embed, typedValueReference)

        if (value == null) {
            // Ensure that next values will not be read because Values are deleted
            addToCache(offset - 1) { _, _ -> }
        } else {
            readEmbeddedValues(
                offset, readValueFromStorage,
                definition, typedValueReference, select, addToCache, addMultiTypeToOutput,
            )
        }
        // Don't process further
        return
    }

    readComplexWithSubDefinition(
        qualifierReader,
        qualifierLength,
        offset,
        readValueFromStorage,
        this,
        definition,
        select,
        typedValueReference,
        addToCache,
        addMultiTypeToOutput
    )
}

/** Read values for a sub definition (used in map values and multi types) */
private fun readComplexWithSubDefinition(
    qualifierReader: (Int) -> Byte,
    qualifierLength: Int,
    offset: Int,
    readValueFromStorage: StorageValueReader,
    parentDefinition: IsPropertyDefinition<*>,
    valueDefinition: IsSubDefinition<out Any, Nothing>,
    select: IsPropRefGraph<*>?,
    reference: IsPropertyReference<*, *, *>,
    addToCache: CacheProcessor,
    valueAdder: AddValue
) = when (valueDefinition) {
    is IsMultiTypeDefinition<*, *, *> -> {
        @Suppress("UNCHECKED_CAST")
        readTypedValue(
            qualifierReader,
            qualifierLength,
            offset,
            readValueFromStorage,
            valueDefinition as IsMultiTypeDefinition<TypeEnum<Any>, Any, IsPropertyContext>,
            select,
            reference,
            addToCache,
            valueAdder
        )
    }
    is IsEmbeddedValuesDefinition<*, *> -> throw missingEmbeddedMarker(reference)
    is IsListDefinition<*, *> -> {
        readQualifierOfType(
            qualifierReader = qualifierReader,
            qualifierLength = qualifierLength,
            currentOffset = offset + 1,
            partOffset = offset,
            definition = valueDefinition,
            index = 0u, // Is ignored by addValueToOutput
            refStoreType = LIST,
            select = select,
            reference = reference,
            addValueToOutput = { _, value -> valueAdder(value) },
            readValueFromStorage = readValueFromStorage,
            addToCache = addToCache
        )
    }
    is IsSetDefinition<*, *> -> {
        readQualifierOfType(
            qualifierReader = qualifierReader,
            qualifierLength = qualifierLength,
            currentOffset = offset + 1,
            partOffset = offset,
            definition = valueDefinition,
            index = 0u, // Is ignored by addValueToOutput
            refStoreType = SET,
            select = select,
            reference = reference,
            addValueToOutput = { _, value -> valueAdder(value) },
            readValueFromStorage = readValueFromStorage,
            addToCache = addToCache
        )
    }
    is IsMapDefinition<*, *, *> -> {
        readQualifierOfType(
            qualifierReader = qualifierReader,
            qualifierLength = qualifierLength,
            currentOffset = offset + 1,
            partOffset = offset,
            definition = valueDefinition,
            index = 0u, // Is ignored by addValueToOutput
            refStoreType = MAP,
            select = select,
            reference = reference,
            addValueToOutput = { _, value -> valueAdder(value) },
            readValueFromStorage = readValueFromStorage,
            addToCache = addToCache
        )
    }
    else -> throw StorageException("Can only use Embedded/MultiType/List/Set/Map as complex value type in $parentDefinition")
}
