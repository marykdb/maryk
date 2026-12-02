package io.maryk.cli

import maryk.datastore.shared.rethrowIfFatal

internal sealed class RecordSubcommandResult {
    data class Success(val lines: List<String>) : RecordSubcommandResult()
    data class Error(val message: String) : RecordSubcommandResult()
}

internal fun runRecordSubcommand(
    tokens: List<String>,
    saveContext: SaveContext?,
    loadContext: LoadContext?,
    deleteContext: DeleteContext?,
    allowStdin: Boolean = true,
    recordExport: RecordExport? = null,
): RecordSubcommandResult {
    if (tokens.isEmpty()) {
        return RecordSubcommandResult.Error(
            "Missing subcommand. Use save, load, set, unset, append, remove, delete, or undelete."
        )
    }

    val command = tokens.first().lowercase()
    val options = tokens.drop(1)

    return when (command) {
        "save" -> {
            if (saveContext == null && (recordExport == null || loadContext == null)) {
                return RecordSubcommandResult.Error("Save not available for this record.")
            }
            when (val parseResult = parseSaveOptions(options, saveContext)) {
                is SaveOptionsResult.Error -> RecordSubcommandResult.Error("Save failed: ${parseResult.message}")
                is SaveOptionsResult.Success -> {
                    val saveOptions = parseResult.options
                    val message = try {
                        if (saveContext != null) {
                            saveContext.save(
                                directory = saveOptions.directory,
                                format = saveOptions.format,
                                includeMeta = saveOptions.includeMeta,
                                packageName = saveOptions.packageName,
                                noDeps = saveOptions.noDeps,
                                legacyDirect = saveOptions.legacyDirect,
                                record = loadContext,
                            )
                        } else {
                            checkNotNull(recordExport).save(checkNotNull(loadContext).exportFileStem(), saveOptions)
                        }
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        return RecordSubcommandResult.Error("Save failed: ${e.message ?: e::class.simpleName}")
                    }
                    RecordSubcommandResult.Success(listOf(message))
                }
            }
        }
        "load" -> {
            val resolvedLoadContext = loadContext
                ?: return RecordSubcommandResult.Error("Load not available for this record.")
            when (val parseResult = parseLoadOptions(options, allowStdin)) {
                is LoadOptionsResult.Error -> RecordSubcommandResult.Error("Load failed: ${parseResult.message}")
                is LoadOptionsResult.Success -> {
                    val loadOptions = parseResult.options
                    val result = try {
                        resolvedLoadContext.loadResult(
                            path = loadOptions.path,
                            format = loadOptions.format,
                            ifVersion = loadOptions.ifVersion,
                            useMeta = loadOptions.useMeta,
                            legacyProtoSchemaPath = loadOptions.legacyProtoSchemaPath,
                        )
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        return RecordSubcommandResult.Error("Load failed: ${e.message ?: e::class.simpleName}")
                    }
                    if (result.success) {
                        RecordSubcommandResult.Success(listOf(result.message))
                    } else {
                        RecordSubcommandResult.Error(result.message)
                    }
                }
            }
        }
        "set", "unset", "append", "remove" -> {
            val resolvedLoadContext = loadContext
                ?: return RecordSubcommandResult.Error("Update not available for this record.")
            val requiresValue = command != "unset"
            when (val parseResult = parseInlineOptions(options, requiresValue)) {
                is InlineOptionsResult.Error -> RecordSubcommandResult.Error(
                    "${command.replaceFirstChar { it.uppercase() }} failed: ${parseResult.message}"
                )
                is InlineOptionsResult.Success -> {
                    val inlineOptions = parseResult.options
                    val result = try {
                        when (command) {
                            "set" -> applySet(resolvedLoadContext, inlineOptions)
                            "unset" -> applyUnset(resolvedLoadContext, inlineOptions)
                            "append" -> applyAppend(resolvedLoadContext, inlineOptions)
                            else -> applyRemove(resolvedLoadContext, inlineOptions)
                        }
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        ApplyResult(
                            "${command.replaceFirstChar { it.uppercase() }} failed: ${e.message ?: e::class.simpleName}",
                            success = false,
                        )
                    }
                    if (result.success) {
                        RecordSubcommandResult.Success(listOf(result.message))
                    } else {
                        RecordSubcommandResult.Error(result.message)
                    }
                }
            }
        }
        "undelete", "restore" -> {
            val resolvedLoadContext = loadContext
                ?: return RecordSubcommandResult.Error("Undelete not available for this record.")
            when (val parseResult = parseVersionGuardOptions(options)) {
                is VersionGuardOptionsResult.Error -> RecordSubcommandResult.Error(
                    "Undelete failed: ${parseResult.message}"
                )
                is VersionGuardOptionsResult.Success -> {
                    val result = try {
                        applyUndelete(resolvedLoadContext, parseResult.options)
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        ApplyResult(
                            "Undelete failed: ${e.message ?: e::class.simpleName}",
                            success = false,
                        )
                    }
                    if (result.success) {
                        RecordSubcommandResult.Success(listOf(result.message))
                    } else {
                        RecordSubcommandResult.Error(result.message)
                    }
                }
            }
        }
        "delete" -> {
            val resolvedDeleteContext = deleteContext
                ?: return RecordSubcommandResult.Error("Delete not available for this record.")
            when (val parseResult = parseDeleteOptions(options)) {
                is DeleteOptionsResult.Error -> RecordSubcommandResult.Error("Delete failed: ${parseResult.message}")
                is DeleteOptionsResult.Success -> {
                    val deleteOptions = parseResult.options
                    val result = try {
                        resolvedDeleteContext.delete(deleteOptions, loadContext)
                    } catch (e: Throwable) {
                        e.rethrowIfFatal()
                        DeleteResult(
                            lines = listOf("Delete failed: ${e.message ?: e::class.simpleName}"),
                            isError = true,
                        )
                    }
                    if (result.isError) {
                        RecordSubcommandResult.Error(result.lines.single())
                    } else {
                        RecordSubcommandResult.Success(result.lines)
                    }
                }
            }
        }
        else -> RecordSubcommandResult.Error("Unknown subcommand: $command")
    }
}
