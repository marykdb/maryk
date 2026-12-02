package io.maryk.cli.commands

import io.maryk.cli.renderTerminalYaml
import maryk.core.query.createRequestContext
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.requests.getChanges
import maryk.core.query.responses.ChangesResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.rethrowIfFatal
import maryk.yaml.YamlWriter

class ChangesCommand : Command {
    override val name: String = "changes"
    override val description: String = "Show versioned changes for a record."

    override fun execute(context: CommandContext, arguments: List<String>): CommandResult {
        val connection = context.state.currentConnection
            ?: return CommandResult(
                lines = listOf("Not connected to any store. Use `connect` first."),
                isError = true,
            )

        if (arguments.size < 2) {
            return CommandResult(
                lines = listOf(
                    "Usage: changes <model> <base64-key> [--from-version <n>] [--to-version <n>] [--limit <n>] [--include-deleted]",
                    "Example: changes Client AbCdEf123 --from-version 10",
                ),
                isError = true,
            )
        }

        val dataStore = connection.dataStore
        val modelToken = arguments[0]
        val keyToken = arguments[1]

        val dataModel = resolveDataModel(dataStore, modelToken)
            ?: return CommandResult(
                lines = listOf(
                    "Unknown model `$modelToken`.",
                    "Run `list` to see available models.",
                ),
                isError = true,
            )

        val key = try {
            dataModel.key(keyToken)
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return CommandResult(
                lines = listOf("Invalid key: ${e.message ?: e::class.simpleName}"),
                isError = true,
            )
        }

        val options = when (val parsed = parseOptions(arguments.drop(2))) {
            is ChangesOptionsResult.Error -> return CommandResult(
                lines = listOf("Changes failed: ${parsed.message}"),
                isError = true,
            )
            is ChangesOptionsResult.Success -> parsed.options
        }

        val response: ChangesResponse<IsRootDataModel> = try {
            val request = dataModel.getChanges(
                key,
                fromVersion = options.fromVersion,
                toVersion = options.toVersion,
                maxVersions = options.maxVersions,
                filterSoftDeleted = !options.includeDeleted,
            )
            runBlocking { dataStore.execute(request) }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return CommandResult(
                lines = listOf("Changes failed: ${e.message ?: e::class.simpleName}"),
                isError = true,
            )
        }

        val requestContext = dataModel.createRequestContext()
        val terminalYaml = renderTerminalYaml(preview = context.state.isInteractiveSession) { write ->
            val writer = YamlWriter(write)
            ChangesResponse.Serializer.writeObjectAsJson(response, writer, requestContext)
        }

        val lines = buildList {
            add("Model: ${dataModel.Meta.name}")
            add("Key: $keyToken")
            add("From version: ${options.fromVersion}")
            add("To version: ${options.toVersion?.toString() ?: "<latest>"}")
            add("Max versions: ${options.maxVersions}")
            add("Include deleted: ${options.includeDeleted}")
            add("Lines: ${terminalYaml.lines.size}")
            if (terminalYaml.shortened) add("Long lines are shortened here. Use `maryk --exec` for complete output.")
            add("----- Changes -----")
            addAll(terminalYaml.lines)
            add("----- End of changes: ${dataModel.Meta.name} $keyToken -----")
        }

        return CommandResult(lines = lines)
    }

    private data class ChangesOptions(
        val fromVersion: ULong,
        val toVersion: ULong?,
        val maxVersions: UInt,
        val includeDeleted: Boolean,
    )

    private sealed class ChangesOptionsResult {
        data class Success(val options: ChangesOptions) : ChangesOptionsResult()
        data class Error(val message: String) : ChangesOptionsResult()
    }

    private fun parseOptions(tokens: List<String>): ChangesOptionsResult {
        var fromVersion: ULong? = null
        var toVersion: ULong? = null
        var maxVersions: UInt? = null
        var includeDeleted = false
        var index = 0

        while (index < tokens.size) {
            val token = tokens[index]
            val option = token.substringBefore('=').lowercase()
            when {
                token.equals("--include-deleted", ignoreCase = true) -> includeDeleted = true
                option == "--from-version" || option == "--to-version" || option == "--limit" -> {
                    val supplied = when (option) {
                        "--from-version" -> fromVersion != null
                        "--to-version" -> toVersion != null
                        else -> maxVersions != null
                    }
                    if (supplied) return ChangesOptionsResult.Error("Provide only one `$option`.")
                    val value = if ('=' in token) token.substringAfter('=') else tokens.getOrNull(++index)
                    if (value.isNullOrBlank()) return ChangesOptionsResult.Error("`$option` requires a value.")
                    val invalid = ChangesOptionsResult.Error("Invalid `$option` value: $value")
                    when (option) {
                        "--from-version" -> fromVersion = value.toULongOrNull() ?: return invalid
                        "--to-version" -> toVersion = value.toULongOrNull() ?: return invalid
                        else -> maxVersions = value.toUIntOrNull() ?: return invalid
                    }
                }
                token.startsWith("--") -> return ChangesOptionsResult.Error("Unknown option: $token")
                else -> return ChangesOptionsResult.Error("Unexpected argument: $token")
            }
            index += 1
        }

        val start = fromVersion ?: 0uL
        if (toVersion != null && start > toVersion) {
            return ChangesOptionsResult.Error("`--from-version` must not exceed `--to-version`.")
        }
        return ChangesOptionsResult.Success(
            ChangesOptions(
                fromVersion = start,
                toVersion = toVersion,
                maxVersions = maxVersions ?: 1000u,
                includeDeleted = includeDeleted,
            )
        )
    }

    private fun resolveDataModel(
        dataModelHolder: IsDataStore,
        token: String,
    ): IsRootDataModel? {
        val byName = dataModelHolder.dataModelIdsByString[token]?.let { dataModelHolder.dataModelsById[it] }
        if (byName != null) {
            return byName
        }

        val numericId = token.toUIntOrNull()
        return numericId?.let { dataModelHolder.dataModelsById[it] }
    }
}
