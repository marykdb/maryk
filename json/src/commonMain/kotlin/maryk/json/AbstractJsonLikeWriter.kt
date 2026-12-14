package maryk.json

import maryk.json.JsonType.ARRAY_VALUE
import maryk.json.JsonType.COMPLEX_FIELD_NAME_END
import maryk.json.JsonType.COMPLEX_FIELD_NAME_START
import maryk.json.JsonType.END_ARRAY
import maryk.json.JsonType.END_OBJ
import maryk.json.JsonType.FIELD_NAME
import maryk.json.JsonType.OBJ_VALUE
import maryk.json.JsonType.START
import maryk.json.JsonType.START_ARRAY
import maryk.json.JsonType.START_OBJ
import maryk.json.JsonType.TAG

/** Describes JSON elements that can be written */
enum class JsonType {
    START,
    START_OBJ,
    END_OBJ,
    FIELD_NAME,
    OBJ_VALUE,
    START_ARRAY,
    END_ARRAY,
    ARRAY_VALUE,
    TAG, // Only available in YAML
    COMPLEX_FIELD_NAME_START, // Only available in YAML
    COMPLEX_FIELD_NAME_END, // Only available in YAML
}

/** Describes JSON complex types */
sealed class JsonEmbedType(val isSimple: Boolean) {
    class Object(isSimple: Boolean) : JsonEmbedType(isSimple)
    class Array(isSimple: Boolean) : JsonEmbedType(isSimple)
    object ComplexField : JsonEmbedType(false)
}

// Shared for the validation of every token. These arrays never leave the writer checks.
private val beforeContainer = arrayOf(
    START, FIELD_NAME, ARRAY_VALUE, START_ARRAY, END_OBJ, END_ARRAY, TAG,
    COMPLEX_FIELD_NAME_START, COMPLEX_FIELD_NAME_END,
)
private val afterObjectValueOrStart = arrayOf(START_OBJ, OBJ_VALUE, END_OBJ, END_ARRAY)
private val afterArrayElementOrStart = arrayOf(START_ARRAY, ARRAY_VALUE, END_ARRAY, END_OBJ, TAG)
private val beforeObjectValue = arrayOf(FIELD_NAME, TAG, COMPLEX_FIELD_NAME_END)

/** Class to implement code which is generic among JSON like writers */
abstract class AbstractJsonLikeWriter : IsJsonLikeWriter {
    protected var lastType: JsonType = START
    protected val typeStack = mutableListOf<JsonEmbedType>()

    override fun writeStartObject(isCompact: Boolean) {
        checkContainerValueAllowed()
        checkTypeIsAllowed(START_OBJ, beforeContainer)
        typeStack.add(JsonEmbedType.Object(isCompact))
    }

    override fun writeEndObject() {
        if (typeStack.lastOrNull() !is JsonEmbedType.Object) {
            throw IllegalJsonOperation("There is no object to close")
        }
        checkTypeIsAllowed(END_OBJ, afterObjectValueOrStart)
        typeStack.removeAt(typeStack.lastIndex)
    }

    override fun writeStartArray(isCompact: Boolean) {
        checkContainerValueAllowed()
        checkTypeIsAllowed(START_ARRAY, beforeContainer)
        typeStack.add(JsonEmbedType.Array(isCompact))
    }

    override fun writeEndArray() {
        if (typeStack.lastOrNull() !is JsonEmbedType.Array) {
            throw IllegalJsonOperation("Json: There is no array to close")
        }
        checkTypeIsAllowed(END_ARRAY, afterArrayElementOrStart)
        typeStack.removeAt(typeStack.lastIndex)
    }

    override fun writeFieldName(name: String) {
        if (typeStack.lastOrNull() !is JsonEmbedType.Object) {
            throw IllegalJsonOperation("Field names can only be written inside objects")
        }
        checkTypeIsAllowed(FIELD_NAME, afterObjectValueOrStart)
    }

    private fun checkContainerValueAllowed() {
        if (typeStack.lastOrNull() is JsonEmbedType.Object &&
            lastType != FIELD_NAME && lastType != TAG && lastType != COMPLEX_FIELD_NAME_END
        ) {
            throw IllegalJsonOperation("Object values require a field name")
        }
    }

    protected fun checkTypeIsAllowed(type: JsonType, allowed: Array<JsonType>) {
        if (lastType !in allowed) {
            throw IllegalJsonOperation("Type $type not allowed after $lastType")
        }
        lastType = type
    }

    /** For writing values in Objects */
    protected fun checkObjectValueAllowed() {
        checkTypeIsAllowed(OBJ_VALUE, beforeObjectValue)
    }

    /** For writing values in Arrays */
    protected fun checkArrayValueAllowed() {
        checkTypeIsAllowed(ARRAY_VALUE, afterArrayElementOrStart)
    }
}
