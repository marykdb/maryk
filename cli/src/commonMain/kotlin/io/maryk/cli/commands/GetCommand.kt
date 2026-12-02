package io.maryk.cli.commands

import io.maryk.cli.LoadContext
import io.maryk.cli.RecordExport
import io.maryk.cli.RecordSubcommandResult
import io.maryk.cli.runRecordSubcommand
import kotlinx.coroutines.runBlocking
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.get
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.rethrowIfFatal

class GetCommand : Command {
    override val name: String = "get"
    override val description: String = "Get a record by base64 key and show it in YAML."

    override fun execute(context: CommandContext, arguments: List<String>): CommandResult {
        val connection = context.state.currentConnection
            ?: return CommandResult(
                lines = listOf("Not connected to any store. Use `connect` first."),
                isError = true,
            )

        if (arguments.size < 2) {
            return CommandResult(
                lines = listOf(
                    "Usage: get <model> <base64-key> [--include-deleted] [subcommand ...]",
                    "Example: get SimpleMarykModel AbCdEf123",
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

        val (includeDeleted, subcommandTokens) = parseOptions(arguments.drop(2))
        val request: GetRequest<IsRootDataModel> = dataModel.get(key, filterSoftDeleted = !includeDeleted)
        val response = try {
            runBlocking {
                dataStore.execute(request)
            }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            return CommandResult(
                lines = listOf("Get failed: ${e.message ?: e::class.simpleName}"),
                isError = true,
            )
        }

        val valuesWithMetaData = response.values.firstOrNull()
            ?: return CommandResult(
                lines = listOf("No data found for key $keyToken in ${dataModel.Meta.name}."),
                isError = true,
            )

        val subcommandName = subcommandTokens.firstOrNull()?.lowercase()
        val loadContext = LoadContext(
            label = "${dataModel.Meta.name} $keyToken",
            dataModel = dataModel,
            key = key,
            dataStore = dataStore,
            includeDeleted = includeDeleted,
        ).withDisplayedVersion(valuesWithMetaData.lastVersion)
        val deleteContext = loadContext.deleteContext()

        if (subcommandTokens.isNotEmpty()) {
            val result = runRecordSubcommand(
                tokens = subcommandTokens,
                saveContext = null,
                loadContext = loadContext,
                deleteContext = deleteContext,
                allowStdin = !context.state.isInteractiveSession,
                recordExport = if (subcommandName == "save") {
                    RecordExport(dataModel, valuesWithMetaData)
                } else {
                    null
                },
            )
            return when (result) {
                is RecordSubcommandResult.Success -> CommandResult(lines = result.lines)
                is RecordSubcommandResult.Error -> CommandResult(
                    lines = listOf(result.message),
                    isError = true,
                )
            }
        }

        if (context.state.isInteractiveSession) {
            val lines = try {
                loadContext.displayRecord(valuesWithMetaData, keyToken)
            } catch (e: Throwable) {
                e.rethrowIfFatal()
                return CommandResult(lines = listOf("Get failed: ${e.message ?: e::class.simpleName}"), isError = true)
            }
            return CommandResult(
                lines = lines,
                deleteContext = deleteContext,
                loadContext = loadContext,
            )
        }

        val export = RecordExport(dataModel, valuesWithMetaData)
        val saveContext = if (context.state.isOneShotMode) null else export.saveContext(keyToken)
        return CommandResult(
            lines = export.displayLines(keyToken, yaml = saveContext?.dataYaml),
            saveContext = saveContext,
            deleteContext = deleteContext,
            loadContext = loadContext,
        )
    }

    private fun resolveDataModel(
        dataModelHolder: DataModelHolder,
        token: String,
    ): IsRootDataModel? {
        val byName = dataModelHolder.dataModelIdsByString[token]?.let { dataModelHolder.dataModelsById[it] }
        if (byName != null) {
            return byName
        }

        val numericId = token.toUIntOrNull()
        return numericId?.let { dataModelHolder.dataModelsById[it] }
    }

    private fun parseOptions(tokens: List<String>): Pair<Boolean, List<String>> {
        if (tokens.isEmpty()) return false to emptyList()
        var includeDeleted = false
        var index = 0
        while (index < tokens.size) {
            val token = tokens[index]
            if (token.equals("--include-deleted", ignoreCase = true)) {
                includeDeleted = true
                index += 1
                continue
            }
            break
        }
        return includeDeleted to tokens.drop(index)
    }
}

private typealias DataModelHolder = IsDataStore
