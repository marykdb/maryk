package maryk.yaml

import maryk.json.JsonToken
import maryk.json.ValueType

/** A finite YAML float with its spelling preserved for readers with a declared numeric width. */
class YamlDecimalValue internal constructor(
    value: Double,
    val text: String,
) : JsonToken.Value<Double>(value, ValueType.Float)
