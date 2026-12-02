package io.maryk.app.data

import maryk.core.query.QueryTextParser
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.LegacyNormalize
import maryk.core.properties.definitions.index.LegacyNormalizeV2
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.isStorageOrderReversed
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.RequestContext
import maryk.core.query.filters.IsFilter
import maryk.core.values.Values
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.orderToScanType
import maryk.datastore.shared.runCatchingNonFatal
import maryk.json.JsonWriter
import maryk.yaml.YamlWriter

internal data class DisplayField(
    val path: String,
    val reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
)

internal fun browserIndexColumns(dataModel: IsRootDataModel): List<DisplayField> {
    val indexes = listOf(dataModel.Meta.keyDefinition) + dataModel.Meta.indexes.orEmpty()
    return indexes.flatMap(::indexColumns).distinctBy { it.path }
}

private fun indexColumns(indexable: IsIndexable): List<DisplayField> {
    if (indexable is Multiple) return indexable.references.flatMap(::indexColumns)
    val reference = orderProperty(indexable) ?: return emptyList()
    return listOf(DisplayField(reference.completeName, reference))
}

internal const val KEY_ORDER_TOKEN = QueryTextParser.KEY_ORDER_TOKEN

internal object ScanQueryParser {
    fun parseFilter(dataModel: IsRootDataModel, raw: String) = QueryTextParser.parseFilter(dataModel, raw)
    fun parseSelectGraph(dataModel: IsRootDataModel, paths: List<String>) = QueryTextParser.parseSelectGraph(dataModel, paths)
    fun parseOrder(dataModel: IsRootDataModel, tokens: List<String>) = QueryTextParser.parseOrder(dataModel, tokens)
    fun parseReferencePaths(tokens: List<String>) = QueryTextParser.parseReferencePaths(tokens)
    fun createRequestContext(dataModel: IsRootDataModel) = QueryTextParser.createRequestContext(dataModel)
}

internal data class BrowserSortOption(
    val label: String,
    val fieldPaths: List<String>,
    private val ascendingTokens: List<String>,
) {
    fun orderTokens(descending: Boolean): List<String> =
        if (descending) ascendingTokens.map { token -> if (token.startsWith('-')) token.drop(1) else "-$token" }
        else ascendingTokens
}

internal fun browserSortOptions(dataModel: IsRootDataModel): List<BrowserSortOption> = buildList {
    val key = dataModel.Meta.keyDefinition
    val keyFields = if (key is Multiple) key.references.mapNotNull(::orderProperty) else listOfNotNull(orderProperty(key))
    add(BrowserSortOption("Key", keyFields.map { it.completeName }, listOf(KEY_ORDER_TOKEN)))
    dataModel.Meta.indexes.orEmpty().forEachIndexed { index, indexable ->
        val components = if (indexable is Multiple) indexable.references else listOf(indexable)
        val fields = components.mapNotNull(::orderProperty)
        if (fields.isEmpty() || fields.size != components.size) return@forEachIndexed

        val reversed = components.map { (it as? IsIndexablePropertyReference<*>)?.isStorageOrderReversed() == true }
        val paths = fields.map { it.completeName }
        val ascending = paths.mapIndexed { position, path ->
            if (reversed[position] != reversed.first()) "-$path" else path
        }
        val preview = paths.take(2).joinToString(", ") + if (paths.size > 2) "…" else ""
        val option = BrowserSortOption("${index + 1} • $preview", paths, ascending)
        val supportsBothDirections = runCatchingNonFatal {
            listOf(false, true).all { descending ->
                val order = ScanQueryParser.parseOrder(dataModel, option.orderTokens(descending))
                (dataModel.orderToScanType(order, emptyList()) as? IndexScan)?.index == indexable
            }
        }.getOrDefault(false)
        if (supportsBothDirections) add(option)
    }
}

private fun orderProperty(indexable: IsIndexable): IsPropertyReference<*, *, *>? = when (indexable) {
    is Reversed<*> -> orderProperty(indexable.reference)
    is Normalize -> orderProperty(indexable.reference)
    is LegacyNormalize -> orderProperty(indexable.reference)
    is LegacyNormalizeV2 -> orderProperty(indexable.reference)
    is ReferenceToMax<*> -> orderProperty(indexable.reference)
    is IsPropertyReference<*, *, *> -> indexable
    else -> null
}

internal fun resolveDisplayFields(
    dataModel: IsRootDataModel,
    paths: List<String>,
    requestContext: RequestContext,
): List<DisplayField> {
    if (paths.isEmpty()) return emptyList()
    return paths.map { path ->
        val reference = dataModel.getPropertyReferenceByName(path, requestContext)
        DisplayField(path, reference)
    }
}

internal fun buildSummary(
    dataModel: IsRootDataModel,
    values: Values<IsRootDataModel>,
    displayFields: List<DisplayField>,
    requestContext: RequestContext,
    maxChars: Int,
): String {
    if (maxChars <= 0) return ""

    if (displayFields.isEmpty()) {
        return summarizeYaml(dataModel, values, requestContext, maxChars)
    }

    val builder = StringBuilder()
    for (field in displayFields) {
        @Suppress("UNCHECKED_CAST")
        val reference = field.reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, Any>
        val value = values[reference]
        val segment = "${field.path}=${formatValue(field.reference, value)}"
        val separator = if (builder.isEmpty()) "" else " | "
        if (builder.length + separator.length + segment.length > maxChars) {
            if (builder.isEmpty()) {
                builder.append(segment.take(maxChars))
            }
            break
        }
        builder.append(separator)
        builder.append(segment)
    }
    return builder.toString()
}

private fun summarizeYaml(
    dataModel: IsRootDataModel,
    values: Values<IsRootDataModel>,
    requestContext: RequestContext,
    maxChars: Int,
): String {
    @Suppress("UNCHECKED_CAST")
    val serializer = dataModel.Serializer as IsDataModelSerializer<
        Values<IsRootDataModel>,
        IsRootDataModel,
        IsPropertyContext,
    >
    val preview = StringBuilder(minOf(maxChars, 256))
    var visibleEnd = 0
    var inAsciiWhitespace = false
    val writer = YamlWriter { fragment ->
        if (visibleEnd == maxChars) return@YamlWriter
        for (char in fragment) {
            val asciiWhitespace = char == ' ' || char in '\t'..'\r'
            if (asciiWhitespace && inAsciiWhitespace) continue
            inAsciiWhitespace = asciiWhitespace
            val normalized = if (asciiWhitespace) ' ' else char
            val whitespace = normalized.isWhitespace()
            if (preview.isEmpty() && whitespace) continue
            if (preview.length < maxChars) preview.append(normalized)
            // A later character can confirm that whitespace at the limit is internal.
            if (!whitespace) {
                visibleEnd = preview.length
                if (visibleEnd == maxChars) break
            }
        }
    }
    serializer.writeJson(values, writer, context = requestContext)
    return preview.substring(0, visibleEnd)
}

internal fun formatValue(
    reference: IsPropertyReference<*, IsPropertyDefinition<*>, *>,
    value: Any?,
): String {
    if (value == null) return "null"
    val definition = reference.propertyDefinition
    val serializable = when (definition) {
        is IsValueDefinitionWrapper<*, *, *, *> -> {
            @Suppress("UNCHECKED_CAST")
            definition.definition as? IsSerializablePropertyDefinition<Any, IsPropertyContext>
        }
        is IsSerializablePropertyDefinition<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            definition as IsSerializablePropertyDefinition<Any, IsPropertyContext>
        }
        else -> null
    }
    val result = if (serializable != null) {
        val output = StringBuilder()
        val writer = YamlWriter { output.append(it) }
        serializable.writeJsonValue(value, writer, null)
        output.toString()
    } else {
        value.toString()
    }
    return result.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
}

internal fun quoteRecordText(value: String): String = buildString {
    JsonWriter { append(it) }.writeString(value)
}
