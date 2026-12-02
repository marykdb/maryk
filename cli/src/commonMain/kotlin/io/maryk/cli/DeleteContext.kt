package io.maryk.cli

data class DeleteContext(
    val label: String,
    val onDelete: (hardDelete: Boolean) -> DeleteResult,
)

internal fun DeleteContext.delete(options: DeleteOptions, record: LoadContext?): DeleteResult {
    val ifVersion = options.ifVersion ?: return onDelete(options.hardDelete)
    return record?.delete(options.hardDelete, ifVersion)
        ?: DeleteResult(lines = listOf("Delete failed: version checks are unavailable for this record."), isError = true)
}

internal fun deletePrompt(label: String, hardDelete: Boolean): String = buildString {
    append("Delete $label")
    if (hardDelete) append(" (hard)")
    append("? Type yes or no.")
}
