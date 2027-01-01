package maryk.json

import maryk.json.JsonComplexType.ARRAY
import maryk.json.JsonComplexType.OBJECT
import maryk.json.JsonToken.ArraySeparator
import maryk.json.JsonToken.EndArray
import maryk.json.JsonToken.EndComplexFieldName
import maryk.json.JsonToken.EndDocument
import maryk.json.JsonToken.EndObject
import maryk.json.JsonToken.FieldName
import maryk.json.JsonToken.JsonException
import maryk.json.JsonToken.NullValue
import maryk.json.JsonToken.ObjectSeparator
import maryk.json.JsonToken.SimpleStartArray
import maryk.json.JsonToken.SimpleStartObject
import maryk.json.JsonToken.StartArray
import maryk.json.JsonToken.StartComplexFieldName
import maryk.json.JsonToken.StartDocument
import maryk.json.JsonToken.StartObject
import maryk.json.JsonToken.Stopped
import maryk.json.JsonToken.Suspended
import maryk.json.JsonToken.Value
import maryk.lib.extensions.isLineBreak
import maryk.lib.extensions.isLowerHexChar

private val skipArray = setOf(ObjectSeparator, ArraySeparator, StartDocument)

private enum class StringReadMode {
    VALUE,
    FIELD_NAME,
}

private enum class NumberReadStage {
    INTEGER_REQUIRED,
    INTEGER_ZERO,
    INTEGER,
    FRACTION_REQUIRED,
    FRACTION,
    EXPONENT_SIGN_OR_DIGIT,
    EXPONENT_REQUIRED,
    EXPONENT,
}

private enum class WhitespaceReadResume {
    RETURN_CURRENT,
    NEXT_TOKEN,
    READ_DOCUMENT,
    FINISH_FIELD_NAME,
    NUMBER_TRAILING,
    FINISH_DOCUMENT,
    ROOT_SCALAR,
}

private interface JsonCharReader {
    fun read(): Char
}

private class LambdaJsonCharReader(
    private val reader: () -> Char?
) : JsonCharReader {
    override fun read(): Char = reader() ?: throw ExceptionWhileReadingJson()
}

private fun Char.unescapedJsonChar(): Char? = when (this) {
    '"', '\\', '/' -> this
    'b' -> '\b'
    'f' -> '\u000C'
    'n' -> '\n'
    'r' -> '\r'
    't' -> '\t'
    else -> null
}

private class StringJsonCharReader(
    private val value: String
) : JsonCharReader {
    var index = 0
        private set

    /** Commit only complete strings. The streaming parser handles Unicode escapes and diagnostics. */
    fun readCompleteString(): String? {
        var start = index
        var end = start
        var decoded: StringBuilder? = null
        while (end < value.length) {
            // Scan an ordinary span without allocating or modifying the reader state.
            while (end < value.length) {
                val next = value[end]
                if (next < ' ' || next == '"' || next == '\\' || next.isSurrogate()) break
                end++
            }
            if (end == value.length) return null
            val char = value[end]
            when {
                char == '"' -> {
                    val text = decoded?.appendRange(value, start, end)?.toString() ?: value.substring(start, end)
                    index = end + 1
                    return text
                }
                char == '\\' -> {
                    val escaped = value.getOrNull(end + 1)?.unescapedJsonChar() ?: return null
                    if (decoded == null) decoded = StringBuilder(maxOf(16, end - start + 1))
                    decoded.appendRange(value, start, end).append(escaped)
                    end++
                    start = end + 1
                }
                char.isHighSurrogate() -> {
                    if (end + 1 >= value.length || !value[end + 1].isLowSurrogate()) return null
                    end++
                }
                else -> return null
            }
            end++
        }
        return null
    }

    override fun read(): Char {
        if (index >= value.length) {
            throw ExceptionWhileReadingJson()
        }
        return value[index++]
    }
}

/** Describes JSON complex types */
internal enum class JsonComplexType {
    OBJECT, ARRAY
}

/** Maximum number of open JSON objects and arrays on one path. */
private const val MAX_JSON_STRUCTURE_DEPTH = 128

/** Persistent stack node so a resumable reader state can capture nesting in constant time. */
private class JsonTypeStack(
    val type: JsonComplexType,
    val previous: JsonTypeStack?,
    val depth: Int
)

/** Reads JSON from the supplied [reader]. Return null to signal end of input. */
class JsonReader private constructor(
    private val reader: JsonCharReader,
    private val capturePartialValues: Boolean
) : IsJsonLikeReader {
    constructor(reader: () -> Char?) : this(LambdaJsonCharReader(reader), true)

    /**
     * Set [capturePartialValues] to false to avoid copying an unfinished field name,
     * string or number into [Suspended.storedValue] at each input boundary.
     * Resume the same reader and consume [completedTokenBeforeSuspension] as usual.
     */
    constructor(capturePartialValues: Boolean, reader: () -> Char?) :
        this(LambdaJsonCharReader(reader), capturePartialValues)

    constructor(json: String) : this(StringJsonCharReader(json), true)

    override var currentToken: JsonToken = StartDocument

    /**
     * The field name or scalar completed by the most recent [nextToken] call
     * if it returned [Suspended] while looking for the following character.
     * Read it once per suspension. Retrying without input clears it, even
     * when [Suspended.lastToken] still describes the same token.
     */
    var completedTokenBeforeSuspension: JsonToken? = null
        private set

    override var columnNumber = 0
    override var lineNumber = 1

    private var storedValue: String? = ""
    private var typeStack: JsonTypeStack? = null
    private var lastChar: Char = ' '
    private var resumedFromSuspension = false
    private var readReplay: String? = null
    private var readReplayIndex = 0
    private var readAttempt: StringBuilder? = null
    private var suspendedState: ReaderState? = null
    private var suspendedReadReplay: String? = null
    private var suspendedAfterToken: ReaderState? = null
    private var suspendedStringRead: StringReadState? = null
    private var suspendedNumberRead: NumberReadState? = null
    private var suspendedFieldName: FieldName? = null
    private var suspendedFieldNamePreviousToken: JsonToken? = null
    private var suspendedWhitespaceRead: WhitespaceReadState? = null
    private var fieldNameColonRead = false

    private data class ReaderState(
        val currentToken: JsonToken,
        val storedValue: String?,
        val typeStack: JsonTypeStack?,
        val lastChar: Char,
        val columnNumber: Int,
        val lineNumber: Int,
        val fieldNameColonRead: Boolean,
    )

    private data class StringReadState(
        val mode: StringReadMode,
        val value: StringBuilder,
        var skipChar: SkipCharType = SkipCharType.None,
    )

    private class NumberReadState {
        val value = StringBuilder()
        var stage = NumberReadStage.INTEGER
        var isFloatingPoint = false

        fun canFinish() = when (stage) {
            NumberReadStage.INTEGER_ZERO, NumberReadStage.INTEGER,
            NumberReadStage.FRACTION, NumberReadStage.EXPONENT -> true
            else -> false
        }
    }

    private class WhitespaceReadState(
        val resume: WhitespaceReadResume,
        var needsRead: Boolean,
        var continuationToken: JsonToken? = null,
        var lastToken: JsonToken? = null,
    )

    override fun nextToken(): JsonToken {
        completedTokenBeforeSuspension = null
        if (resumedFromSuspension) {
            resumedFromSuspension = false
        } else {
            storedValue = ""
        }
        val state = captureState()
        val previousReadAttempt = readAttempt
        readAttempt = null
        try {
            when (currentToken) {
                StartDocument -> {
                    lastChar = readSkipWhitespace(WhitespaceReadResume.READ_DOCUMENT)
                    readDocumentValue()
                }
                is StartObject -> {
                    pushType(OBJECT)
                    when (lastChar) {
                        '}' -> endObject()
                        '"' -> readFieldName()
                        else -> throwJsonException()
                    }
                }
                EndObject -> {
                    continueComplexRead()
                }
                is StartArray -> {
                    pushType(ARRAY)
                    if (lastChar == ']') {
                        endArray()
                    } else {
                        readValue(this::constructJsonValueToken)
                    }
                }
                EndArray -> {
                    continueComplexRead()
                }
                is FieldName -> {
                    readValue(this::constructJsonValueToken)
                }
                is Value<*> -> {
                    when {
                        typeStack == null -> finishDocumentRead()
                        typeStack?.type == OBJECT -> readObject()
                        else -> readArray()
                    }
                }
                ObjectSeparator -> {
                    when (lastChar) {
                        '"' -> readFieldName()
                        else -> throwJsonException()
                    }
                }
                ArraySeparator -> {
                    readValue(this::constructJsonValueToken)
                }
                is Suspended -> {
                    val whitespaceRead = suspendedWhitespaceRead
                    if (whitespaceRead != null) {
                        currentToken = whitespaceRead.continuationToken ?: (currentToken as Suspended).lastToken
                        resumedFromSuspension = true
                        continueWhitespaceRead()
                        return resumeAfterWhitespace(whitespaceRead.resume)
                    }
                    if (suspendedStringRead != null) {
                        currentToken = (currentToken as Suspended).lastToken
                        resumedFromSuspension = true
                        read()
                        continueStringRead()
                        return if (currentToken in skipArray) nextToken() else currentToken
                    }
                    if (suspendedNumberRead != null) {
                        currentToken = (currentToken as Suspended).lastToken
                        resumedFromSuspension = true
                        continueNumberRead()
                        return if (currentToken in skipArray) nextToken() else currentToken
                    }
                    if (suspendedFieldName != null) {
                        currentToken = suspendedFieldName!!
                        resumedFromSuspension = true
                        continueFieldName()
                        return if (currentToken in skipArray) nextToken() else currentToken
                    }
                    val suspendedAfterToken = this.suspendedAfterToken
                    if (suspendedAfterToken != null) {
                        this.suspendedAfterToken = null
                        restore(suspendedAfterToken)
                        try {
                            readSkipWhitespace(WhitespaceReadResume.NEXT_TOKEN)
                        } catch (_: ExceptionWhileReadingJson) {
                            suspendedWhitespaceRead?.continuationToken = currentToken
                            this.suspendedAfterToken = captureState()
                            currentToken = Suspended(currentToken, storedValue)
                            return currentToken
                        }
                        return nextToken()
                    }
                    val suspendedState = this.suspendedState ?: return currentToken
                    restore(suspendedState)
                    this.suspendedState = null
                    readReplay = suspendedReadReplay
                    readReplayIndex = 0
                    suspendedReadReplay = null
                    resumedFromSuspension = true
                    return nextToken()
                }
                is Stopped -> {
                    return currentToken
                }
                StartComplexFieldName, EndComplexFieldName -> {
                    throw JsonWriteException("Start and End ComplexFieldName not possible in JSON")
                }
            }
        } catch (_: ExceptionWhileReadingJson) {
            val partialValue = storedValue
            val stringRead = suspendedStringRead
            val numberRead = suspendedNumberRead
            val whitespaceRead = suspendedWhitespaceRead
            if (whitespaceRead != null) {
                whitespaceRead.continuationToken = currentToken
                val advancesPastToken =
                    whitespaceRead.resume == WhitespaceReadResume.NEXT_TOKEN ||
                    whitespaceRead.resume == WhitespaceReadResume.ROOT_SCALAR ||
                    whitespaceRead.resume == WhitespaceReadResume.NUMBER_TRAILING
                if (whitespaceRead.lastToken == null && advancesPastToken &&
                    (currentToken is Value<*> || currentToken is FieldName)
                ) {
                    completedTokenBeforeSuspension = currentToken
                }
                val lastToken = whitespaceRead.lastToken ?: if (advancesPastToken) currentToken else lastResumableToken(state.currentToken)
                whitespaceRead.lastToken = lastToken
                currentToken = Suspended(lastToken, partialValue)
            } else if (stringRead != null || numberRead != null) {
                val snapshot = if (capturePartialValues) (stringRead?.value ?: numberRead!!.value).toString() else null
                currentToken = Suspended(currentToken, snapshot)
            } else if (currentToken is FieldName && !fieldNameColonRead) {
                suspendedFieldName = currentToken as FieldName
                currentToken = Suspended(suspendedFieldNamePreviousToken ?: state.currentToken, partialValue)
            } else if (
                currentToken !== state.currentToken &&
                (currentToken is Value<*> || (currentToken is FieldName && fieldNameColonRead))
            ) {
                suspendedAfterToken = captureState()
                completedTokenBeforeSuspension = currentToken
                suspendedState = null
                suspendedReadReplay = null
                readReplay = null
                readReplayIndex = 0
                currentToken = Suspended(suspendedAfterToken!!.currentToken, partialValue)
            } else {
                val remainingReplay = readReplay?.let { it.substring(readReplayIndex) }.orEmpty()
                restore(state)
                suspendedState = state
                suspendedReadReplay = readAttempt?.toString().orEmpty() + remainingReplay
                readReplay = null
                readReplayIndex = 0
                currentToken = Suspended(state.currentToken, partialValue)
            }
        } catch (e: InvalidJsonContent) {
            currentToken = JsonException(e)
            e.columnNumber = this.columnNumber
            e.lineNumber = this.lineNumber
            throw e
        } finally {
            readAttempt = previousReadAttempt
        }

        return if (currentToken in skipArray) nextToken() else currentToken
    }

    private fun restore(state: ReaderState) {
        currentToken = state.currentToken
        storedValue = state.storedValue
        typeStack = state.typeStack
        lastChar = state.lastChar
        columnNumber = state.columnNumber
        lineNumber = state.lineNumber
        fieldNameColonRead = state.fieldNameColonRead
    }

    private fun lastResumableToken(token: JsonToken): JsonToken = when (token) {
        is Suspended -> lastResumableToken(token.lastToken)
        else -> token
    }

    private fun captureState() = ReaderState(
        currentToken = currentToken,
        storedValue = storedValue,
        typeStack = typeStack,
        lastChar = lastChar,
        columnNumber = columnNumber,
        lineNumber = lineNumber,
        fieldNameColonRead = fieldNameColonRead,
    )

    private fun constructJsonValueToken(it: Any?) =
        when (it) {
            null -> NullValue
            is Boolean -> Value(it, ValueType.Bool)
            is String -> Value(it, ValueType.String)
            is Double -> Value(it, ValueType.Float)
            is Long -> Value(it, ValueType.Int)
            else -> Value(it.toString(), ValueType.String)
        }

    private fun readDocumentValue() {
        when (lastChar) {
            '{' -> startObject()
            '[' -> startArray()
            '"' -> readStringValue(StringReadMode.VALUE)
            else -> readValue(this::constructJsonValueToken)
        }
    }

    override fun skipUntilNextField(handleSkipToken: ((JsonToken) -> Unit)?) {
        val startDepth = typeStack?.depth ?: 0
        nextToken()
        while (
            // Continue while there is not a field name on current stack depth or object has ended at below stack depth
            !((currentToken is FieldName && (this.typeStack?.depth ?: 0) <= startDepth) || (currentToken is EndObject && (this.typeStack?.depth ?: 0) < startDepth))
            && currentToken !is Stopped
        ) {
            handleSkipToken?.invoke(this.currentToken)
            nextToken()
        }
    }

    private fun read() = try {
        val replay = readReplay
        val previous = lastChar
        lastChar = if (replay != null && readReplayIndex < replay.length) {
            replay[readReplayIndex++].also {
                if (readReplayIndex == replay.length) {
                    readReplay = null
                    readReplayIndex = 0
                }
            }
        } else {
            reader.read()
        }
        if (lastChar.isLineBreak()) {
            // lastChar survives suspension, even when a chunk ends between CR and LF.
            if (previous != '\r' || lastChar != '\n') lineNumber += 1
            columnNumber = 0
        } else {
            columnNumber += 1
        }
    } catch (_: ExceptionWhileReadingJson) {
        throw ExceptionWhileReadingJson()
    }

    private fun readSkipWhitespace(resume: WhitespaceReadResume = WhitespaceReadResume.RETURN_CURRENT): Char {
        suspendedWhitespaceRead = WhitespaceReadState(resume, needsRead = true)
        continueWhitespaceRead()
        return lastChar
    }

    private fun skipWhiteSpace(resume: WhitespaceReadResume = WhitespaceReadResume.RETURN_CURRENT) {
        if (lastChar.isJsonWhitespace()) {
            suspendedWhitespaceRead = WhitespaceReadState(resume, needsRead = false)
            continueWhitespaceRead()
        }
    }

    private fun continueWhitespaceRead() {
        val whitespaceRead = suspendedWhitespaceRead ?: return
        if (whitespaceRead.needsRead) {
            read()
            whitespaceRead.needsRead = false
        }
        while (lastChar.isJsonWhitespace()) {
            read()
        }
        suspendedWhitespaceRead = null
    }

    private fun resumeAfterWhitespace(resume: WhitespaceReadResume): JsonToken = when (resume) {
        WhitespaceReadResume.RETURN_CURRENT -> currentToken
        WhitespaceReadResume.NEXT_TOKEN -> nextToken()
        WhitespaceReadResume.READ_DOCUMENT -> {
            readDocumentValue()
            if (currentToken in skipArray) nextToken() else currentToken
        }
        WhitespaceReadResume.FINISH_FIELD_NAME -> {
            finishFieldName()
            currentToken
        }
        WhitespaceReadResume.NUMBER_TRAILING -> {
            validateNumberTrailingCharacter()
            nextToken()
        }
        WhitespaceReadResume.FINISH_DOCUMENT -> throwJsonException()
        WhitespaceReadResume.ROOT_SCALAR -> {
            if (typeStack == null) throwJsonException()
            nextToken()
        }
    }

    private fun continueComplexRead() {
        when {
            typeStack == null -> finishDocumentRead()
            else -> when (typeStack!!.type) {
                OBJECT -> readObject()
                ARRAY -> readArray()
            }
        }
    }

    private fun finishDocumentRead() {
        try {
            readSkipWhitespace(WhitespaceReadResume.FINISH_DOCUMENT)
            throwJsonException()
        } catch (_: ExceptionWhileReadingJson) {
            suspendedWhitespaceRead = null
            currentToken = EndDocument
        }
    }

    private fun readArray() {
        when (lastChar) {
            ',' -> {
                currentToken = ArraySeparator
                readSkipWhitespace(WhitespaceReadResume.NEXT_TOKEN)
            }
            ']' -> endArray()
            else -> throwJsonException()
        }
    }

    private fun readObject() {
        when (lastChar) {
            ',' -> {
                currentToken = ObjectSeparator
                readSkipWhitespace(WhitespaceReadResume.NEXT_TOKEN)
            }
            '}' -> endObject()
            else -> throwJsonException()
        }
    }

    private fun readValue(currentTokenCreator: (value: Any?) -> JsonToken) {
        when (this.lastChar) {
            '{' -> startObject()
            '[' -> startArray()
            '"' -> readStringValue(StringReadMode.VALUE)
            '-' -> readNumber(true)
            'n' -> readNullValue(currentTokenCreator)
            't' -> readTrue(currentTokenCreator)
            'f' -> readFalse(currentTokenCreator)
            else -> {
                if (lastChar in '0'..'9') {
                    readNumber(false)
                } else {
                    throwJsonException()
                }
            }
        }
    }

    private fun readNumber(startedWithMinus: Boolean) {
        suspendedNumberRead = NumberReadState().also { numberRead ->
            when {
                startedWithMinus -> {
                    numberRead.value.append('-')
                    numberRead.stage = NumberReadStage.INTEGER_REQUIRED
                }
                lastChar == '0' -> {
                    numberRead.value.append(lastChar)
                    numberRead.stage = NumberReadStage.INTEGER_ZERO
                }
                else -> numberRead.value.append(lastChar)
            }
        }
        continueNumberRead()
    }

    private fun continueNumberRead() {
        val numberRead = suspendedNumberRead ?: return
        while (true) {
            try {
                read()
            } catch (error: ExceptionWhileReadingJson) {
                if (typeStack == null && numberRead.canFinish()) {
                    finishNumber(reachedDefinitiveRootEnd = true)
                    return
                }
                if (typeStack == null) {
                    throwJsonException()
                }
                throw error
            }

            when (numberRead.stage) {
                NumberReadStage.INTEGER_REQUIRED -> when {
                    lastChar == '0' -> {
                        numberRead.value.append(lastChar)
                        numberRead.stage = NumberReadStage.INTEGER_ZERO
                    }
                    lastChar in '0'..'9' -> {
                        numberRead.value.append(lastChar)
                        numberRead.stage = NumberReadStage.INTEGER
                    }
                    else -> throwJsonException()
                }
                NumberReadStage.INTEGER_ZERO -> when (lastChar) {
                    '.' -> startFraction(numberRead)
                    'e', 'E' -> startExponent(numberRead)
                    else -> if (lastChar in '0'..'9') throwJsonException() else finishNumber()
                }
                NumberReadStage.INTEGER -> when (lastChar) {
                    '.' -> startFraction(numberRead)
                    'e', 'E' -> startExponent(numberRead)
                    else -> if (lastChar in '0'..'9') numberRead.value.append(lastChar) else finishNumber()
                }
                NumberReadStage.FRACTION_REQUIRED -> {
                    if (lastChar !in '0'..'9') throwJsonException()
                    numberRead.value.append(lastChar)
                    numberRead.stage = NumberReadStage.FRACTION
                }
                NumberReadStage.FRACTION -> when (lastChar) {
                    'e', 'E' -> startExponent(numberRead)
                    else -> if (lastChar in '0'..'9') numberRead.value.append(lastChar) else finishNumber()
                }
                NumberReadStage.EXPONENT_SIGN_OR_DIGIT -> when {
                    lastChar == '+' || lastChar == '-' -> {
                        numberRead.value.append(lastChar)
                        numberRead.stage = NumberReadStage.EXPONENT_REQUIRED
                    }
                    lastChar in '0'..'9' -> {
                        numberRead.value.append(lastChar)
                        numberRead.stage = NumberReadStage.EXPONENT
                    }
                    else -> throwJsonException()
                }
                NumberReadStage.EXPONENT_REQUIRED -> {
                    if (lastChar !in '0'..'9') throwJsonException()
                    numberRead.value.append(lastChar)
                    numberRead.stage = NumberReadStage.EXPONENT
                }
                NumberReadStage.EXPONENT -> {
                    if (lastChar in '0'..'9') numberRead.value.append(lastChar) else finishNumber()
                }
            }

            if (suspendedNumberRead == null) return
        }
    }

    private fun startFraction(numberRead: NumberReadState) {
        numberRead.value.append(lastChar)
        numberRead.stage = NumberReadStage.FRACTION_REQUIRED
        numberRead.isFloatingPoint = true
    }

    private fun startExponent(numberRead: NumberReadState) {
        numberRead.value.append(lastChar)
        numberRead.stage = NumberReadStage.EXPONENT_SIGN_OR_DIGIT
        numberRead.isFloatingPoint = true
    }

    private fun finishNumber(reachedDefinitiveRootEnd: Boolean = false) {
        val numberRead = suspendedNumberRead ?: return
        val value = numberRead.value.toString()
        currentToken = try {
            if (numberRead.isFloatingPoint) {
                val double = value.toDouble()
                if (!double.isFinite()) throwJsonException()
                constructJsonValueToken(double)
            } else {
                constructJsonValueToken(value.toLong())
            }
        } catch (_: NumberFormatException) {
            throwJsonException()
        }
        suspendedNumberRead = null

        if (!reachedDefinitiveRootEnd) {
            try {
                skipWhiteSpace(WhitespaceReadResume.NUMBER_TRAILING)
            } catch (error: ExceptionWhileReadingJson) {
                if (typeStack != null) {
                    throw error
                }
                suspendedWhitespaceRead = null
            }
            validateNumberTrailingCharacter()
        }
    }

    private fun validateNumberTrailingCharacter() {
        if (typeStack == null && !lastChar.isJsonWhitespace()) {
            throwJsonException()
        }
    }

    private fun readFalse(currentTokenCreator: (value: Any?) -> JsonToken) {
        for (it in "alse") {
            readKeywordCharacter()
            if (lastChar != it) {
                throwJsonException()
            }
        }
        currentToken = currentTokenCreator(false)

        readAfterRootScalar()
    }

    private fun readTrue(currentTokenCreator: (value: Any?) -> JsonToken) {
        ("rue").forEach {
            readKeywordCharacter()
            if (lastChar != it) {
                throwJsonException()
            }
        }
        currentToken = currentTokenCreator(true)

        readAfterRootScalar()
    }

    private fun readNullValue(currentTokenCreator: (value: String?) -> JsonToken) {
        for (it in "ull") {
            readKeywordCharacter()
            if (lastChar != it) {
                throwJsonException()
            }
        }
        storedValue = null

        currentToken = currentTokenCreator(null)

        readAfterRootScalar()
    }

    private fun readAfterRootScalar() {
        try {
            readSkipWhitespace(WhitespaceReadResume.ROOT_SCALAR)
        } catch (error: ExceptionWhileReadingJson) {
            if (typeStack == null) {
                suspendedWhitespaceRead = null
                return
            }
            throw error
        }
        if (typeStack == null) {
            throwJsonException()
        }
    }

    private fun readKeywordCharacter() {
        try {
            read()
            // Only a partial true/false/null needs replay. Strings, numbers and
            // whitespace already retain their own continuation state.
            if (readAttempt == null) readAttempt = StringBuilder(4)
            readAttempt?.append(lastChar)
        } catch (error: ExceptionWhileReadingJson) {
            if (typeStack == null) {
                throwJsonException()
            }
            throw error
        }
    }

    private fun readFieldName() {
        fieldNameColonRead = false
        suspendedFieldNamePreviousToken = currentToken
        readStringValue(StringReadMode.FIELD_NAME)
    }

    private fun finishFieldName() {
        if (lastChar != ':') {
            throwJsonException()
        }
        fieldNameColonRead = true
        suspendedFieldName = null
        suspendedFieldNamePreviousToken = null
        readSkipWhitespace(WhitespaceReadResume.NEXT_TOKEN)
    }

    private fun continueFieldName() {
        readSkipWhitespace(WhitespaceReadResume.FINISH_FIELD_NAME)
        finishFieldName()
    }

    private sealed class SkipCharType {
        object None : SkipCharType()
        object StartNewEscaped : SkipCharType()
        class UtfChar : SkipCharType() {
            var code = 0
            var remaining = 4
        }
    }

    private fun readStringValue(
        mode: StringReadMode,
    ) {
        if (reader is StringJsonCharReader && readReplay == null && storedValue.isNullOrEmpty()) {
            val start = reader.index
            val text = reader.readCompleteString()
            if (text != null) {
                lastChar = '"'
                columnNumber += reader.index - start
                storedValue = text
                finishString(mode)
                return
            }
        }
        suspendedStringRead = StringReadState(mode, StringBuilder(storedValue.orEmpty()))
        read()
        continueStringRead()
    }

    private fun continueStringRead() {
        val stringRead = suspendedStringRead ?: return
        while (lastChar != '"' || stringRead.skipChar != SkipCharType.None) {
            if (lastChar.isLineBreak()) {
                throwJsonException()
            }
            val skipChar = stringRead.skipChar
            if (skipChar == SkipCharType.None && lastChar < ' ') {
                throwJsonException()
            }

            stringRead.skipChar = when (skipChar) {
                SkipCharType.None -> when (lastChar) {
                    '\\' -> SkipCharType.StartNewEscaped
                    else -> {
                        stringRead.value.append(lastChar)
                        SkipCharType.None
                    }
                }
                SkipCharType.StartNewEscaped -> if (lastChar == 'u') {
                    SkipCharType.UtfChar()
                } else {
                    stringRead.value.append(lastChar.unescapedJsonChar() ?: throwJsonException())
                    SkipCharType.None
                }
                is SkipCharType.UtfChar -> if (lastChar.lowercaseChar().isLowerHexChar()) {
                    skipChar.code = (skipChar.code shl 4) or lastChar.digitToInt(16)
                    if (--skipChar.remaining == 0) {
                        stringRead.value.append(skipChar.code.toChar())
                        SkipCharType.None
                    } else {
                        skipChar
                    }
                } else {
                    throwJsonException()
                }
            }
            read()
        }
        storedValue = stringRead.value.toString()
        if (storedValue!!.hasUnpairedSurrogates()) {
            throwJsonException()
        }
        finishString(stringRead.mode)
    }

    private fun finishString(mode: StringReadMode) {
        currentToken = when (mode) {
            StringReadMode.VALUE -> constructJsonValueToken(storedValue)
            StringReadMode.FIELD_NAME -> FieldName(storedValue)
        }
        storedValue = ""
        suspendedStringRead = null
        if (typeStack != null) {
            readSkipWhitespace(
                if (mode == StringReadMode.FIELD_NAME) {
                    WhitespaceReadResume.FINISH_FIELD_NAME
                } else {
                    WhitespaceReadResume.NEXT_TOKEN
                }
            )
        }
        if (mode == StringReadMode.FIELD_NAME) {
            finishFieldName()
        }
    }

    private fun startObject() {
        currentToken = SimpleStartObject
        readSkipWhitespace(WhitespaceReadResume.RETURN_CURRENT)
    }

    private fun endObject() {
        popType()
        currentToken = EndObject
        if (typeStack != null) {
            readSkipWhitespace(WhitespaceReadResume.RETURN_CURRENT)
        }
    }

    private fun startArray() {
        currentToken = SimpleStartArray
        readSkipWhitespace(WhitespaceReadResume.RETURN_CURRENT)
    }

    private fun endArray() {
        popType()
        currentToken = EndArray
        if (typeStack != null) {
            readSkipWhitespace(WhitespaceReadResume.RETURN_CURRENT)
        }
    }

    private fun throwJsonException(): Nothing {
        throw InvalidJsonContent("Invalid character '$lastChar' after $currentToken")
    }

    private fun pushType(type: JsonComplexType) {
        val depth = (typeStack?.depth ?: 0) + 1
        if (depth > MAX_JSON_STRUCTURE_DEPTH) {
            throw InvalidJsonContent("JSON structure nesting exceeds $MAX_JSON_STRUCTURE_DEPTH")
        }
        typeStack = JsonTypeStack(type, typeStack, depth)
    }

    private fun popType() {
        val currentType = typeStack ?: throwJsonException()
        typeStack = currentType.previous
    }
}

private fun String.hasUnpairedSurrogates(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index]
        when {
            char.isHighSurrogate() -> {
                if (index + 1 >= length || !this[index + 1].isLowSurrogate()) {
                    return true
                }
                index++
            }
            char.isLowSurrogate() -> return true
        }
        index++
    }
    return false
}

private fun Char.isJsonWhitespace() = this == ' ' || this == '\t' || this == '\n' || this == '\r'
