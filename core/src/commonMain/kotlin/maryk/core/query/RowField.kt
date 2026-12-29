package maryk.core.query

import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.*
import maryk.core.properties.types.TypedValue
import maryk.core.properties.enum.IndexedEnum
import maryk.core.values.Values as Row
import maryk.refs.Branch
import maryk.refs.Ref
import maryk.refs.Step

/**
 * Resolve against the schema once, before reading any rows. Validating a partial parent as a
 * complete record would reject missing siblings. Check its owner and validate only selected leaves.
 */
internal class RowField(root: IsValuesDataModel, ref: Ref<*, *>) {
    private class Part(
        val step: Step,
        val owner: IsValuesDataModel?,
        val definition: IsPropertyDefinition<*>
    )
    @OptIn(maryk.refs.GeneratedRefApi::class)
    private val convert = ref.restorer()
    private val lastWildcard = ref.path.indexOfLast { it.branch == Branch.Each }
    private val parts: List<Part>
    private val leaf: IsPropertyDefinition<*>
    private val checkEnums: EnumCheck?

    init {
        var child: IsPropertyDefinition<*>? = null
        parts = ref.path.mapIndexed { depth, step ->
            val owner = when {
                depth == 0 -> root
                step.index == 0u -> null // a second qualifier on an anonymous value
                else -> (child as IsEmbeddedValuesDefinition<*, *>).dataModel
            }
            val definition = owner?.fieldAt(step)?.definition ?: requireNotNull(child)
            child = when (val branch = step.branch) {
                null -> definition
                is Branch.Key -> when (definition) {
                    is IsSetDefinition<*, *> -> definition.valueDefinition
                    else -> (definition as IsMapDefinition<*, *, *>).valueDefinition
                }
                Branch.Each -> (definition as IsMapDefinition<*, *, *>).valueDefinition
                is Branch.Item -> (definition as IsListDefinition<*, *>).valueDefinition
                is Branch.Case -> {
                    val multi = definition as IsMultiTypeDefinition<*, *, *>
                    require(multi.typeEnum.resolve(branch.type.index) === branch.type) { "Foreign case at ${step.name}" }
                    requireNotNull(multi.definition(branch.type.index))
                }
            }
            Part(step, owner, definition)
        }
        leaf = requireNotNull(child)
        checkEnums = leaf.enumCheck(parts.last().step.name)
    }

    // Match eachRef's orEmpty() when a parent is absent before a wildcard.
    private fun absent(from: Int): Any? = if (from <= lastWildcard) emptyMap<Any, Any?>() else null

    fun read(row: Row<*>): Any? = read(row, 0)

    private fun read(current: Any, depth: Int): Any? {
        val part = parts[depth]
        val step = part.step
        val raw = if (part.owner == null) current else {
            require(current is Row<*> && current.dataModel === part.owner) { "Foreign model at ${step.name}" }
            current.original(step.index) ?: run {
                require(!part.definition.required || step.branch != null) { "Missing required field ${step.name}" }
                return absent(depth)
            }
        }
        return when (val branch = step.branch) {
            null -> next(raw, depth)
            is Branch.Key -> if (part.definition is IsSetDefinition<*, *>) {
                if (branch.key in (raw as Set<*>)) next(branch.key, depth) else absent(depth + 1)
            } else {
                val map = raw as Map<*, *>
                val value = map[branch.key]
                if (value == null && branch.key !in map) absent(depth + 1) else next(requireNotNull(value), depth)
            }
            Branch.Each -> {
                val key = (part.definition as IsMapDefinition<*, *, *>).keyDefinition
                (raw as Map<*, *>).mapValues {
                    val member = requireNotNull(it.key)
                    key.validateValueWithRef(newValue = member)
                    if (key is EnumDefinition<*>) key.checkOwner(member, step.name)
                    next(requireNotNull(it.value), depth)
                }
            }
            is Branch.Item -> {
                val list = raw as List<*>
                val index = branch.position.toInt()
                if (index in list.indices) next(requireNotNull(list[index]), depth) else absent(depth + 1)
            }
            is Branch.Case -> {
                val typed = raw as TypedValue<*, *>
                val multi = part.definition as IsMultiTypeDefinition<*, *, *>
                require(multi.typeEnum.resolve(typed.type.index) === typed.type) { "Foreign case at ${step.name}" }
                if (typed.type === branch.type) next(typed.value, depth) else absent(depth + 1)
            }
        }
    }

    private fun next(value: Any, depth: Int): Any? {
        if (depth < parts.lastIndex) return read(value, depth + 1)
        // The generated embedded bridge checks model identity and validates the whole child.
        if (leaf !is IsEmbeddedValuesDefinition<*, *>) leaf.validateValueWithRef(newValue = value)
        checkEnums?.invoke(value)
        return convert(value)
    }
}

// Native validation checks the numeric index. A different enum family can reuse the same
// index. Preserve forward-compatible unknown values produced by the declared factory.
private fun EnumDefinition<*>.checkOwner(value: Any, name: String) {
    val index = (value as IndexedEnum).index
    val known = enum.resolve(index)
    require(known === value || known != null && known::class == value::class && enum.cases().none { it.index == index }) {
        "Foreign enum at $name"
    }
}

private typealias EnumCheck = (Any) -> Unit

/** Compile only the paths containing enums. Ordinary collections need no second traversal. */
private fun IsPropertyDefinition<*>.enumCheck(name: String): EnumCheck? = when (this) {
    is EnumDefinition<*> -> { value -> checkOwner(value, name) }
    is IsCollectionDefinition<*, *, *, *> -> valueDefinition.enumCheck(name)?.let { check ->
        { value -> for (item in value as Collection<*>) check(requireNotNull(item)) }
    }
    is IsMapDefinition<*, *, *> -> {
        val key = keyDefinition.enumCheck(name)
        val item = valueDefinition.enumCheck(name)
        if (key == null && item == null) null else { value ->
            for ((k, v) in value as Map<*, *>) {
                key?.invoke(requireNotNull(k))
                item?.invoke(requireNotNull(v))
            }
        }
    }
    else -> null
}
