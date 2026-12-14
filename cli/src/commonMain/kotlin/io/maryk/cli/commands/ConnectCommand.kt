package io.maryk.cli.commands

import io.maryk.cli.CliInteraction
import io.maryk.cli.DirectoryResolution
import io.maryk.cli.FoundationDbStoreConnection
import io.maryk.cli.InteractionResult
import io.maryk.cli.OptionSelectorInteraction
import io.maryk.cli.OptionSelectorInteraction.Option
import io.maryk.cli.OptionSelectorInteraction.Selection
import io.maryk.cli.RocksDbStoreConnection
import io.maryk.cli.StoreType
import io.maryk.cli.readEnvironmentVariable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.model.readStoredModelDefinitionsFromDirectory
import maryk.datastore.shared.recoverNonFatal
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBWriteDurability
import maryk.datastore.rocksdb.model.inspectStoredRocksDbCatalog
import maryk.file.File

class ConnectCommand(
    private val rocksDbConnector: RocksDbConnector = DefaultRocksDbConnector,
    private val foundationDbConnector: FoundationDbConnector = DefaultFoundationDbConnector,
) : Command {
    override val name: String = "connect"
    override val description: String = "Connect to a Maryk store (RocksDB, FoundationDB)."

    override fun execute(context: CommandContext, arguments: List<String>): CommandResult {
        context.state.currentConnection?.let { current ->
            val descriptor = when (current) {
                is RocksDbStoreConnection -> "${current.type.displayName} at ${current.directory}"
                else -> current.type.displayName
            }
            return CommandResult(
                lines = listOf(
                    "Already connected to $descriptor.",
                    "Use `disconnect` before running `connect` again.",
                ),
                isError = true,
            )
        }

        if (arguments.isEmpty()) {
            context.state.startInteraction(StoreSelectionInteraction(context))
            return CommandResult(
                lines = listOf(
                    "Interactive connect setup started.",
                    "Follow the prompts to choose a store and configure the connection.",
                    "Type `cancel` at any prompt to stop.",
                ),
            )
        }

        val storeToken = arguments.first().lowercase()
        val remaining = arguments.drop(1)

        return when (storeToken) {
            "rocksdb", "rocks" -> connectRocksDb(context, remaining)
            "foundationdb", "fdb" -> connectFoundationDb(context, remaining)
            else -> CommandResult(
                lines = buildList {
                    add("Unknown store type `$storeToken`.")
                    add("Supported stores: rocksdb (local embedded), foundationdb.")
                    add("Run `connect` without arguments for an interactive setup.")
                    add("Usage: connect rocksdb --dir <directory> [--sync-wal]")
                },
                isError = true,
            )
        }
    }

    private fun connectRocksDb(
        context: CommandContext,
        arguments: List<String>,
    ): CommandResult {
        return when (val parseResult = parseDirectory(arguments)) {
            is ParseDirectoryResult.Error -> CommandResult(
                lines = listOf(
                    "Store type: ${StoreType.ROCKS_DB.displayName}",
                    "Status: failed - ${parseResult.reason}",
                    "Provide a directory with `connect rocksdb --dir <directory>` or use interactive mode by typing `connect`.",
                ),
                isError = true,
            )
            is ParseDirectoryResult.Success -> when (val result = connectToRocksDb(context, parseResult.rawDirectory, parseResult.syncWal)) {
                is RocksDbConnectResult.Success -> CommandResult(lines = result.lines)
                is RocksDbConnectResult.Error -> CommandResult(lines = result.lines, isError = true)
            }
        }
    }

    private fun connectFoundationDb(
        context: CommandContext,
        arguments: List<String>,
    ): CommandResult {
        return when (val parseResult = parseFoundationOptions(arguments)) {
            is ParseFoundationOptionsResult.Error -> CommandResult(
                lines = listOf(
                    "Store type: ${StoreType.FOUNDATION_DB.displayName}",
                    "Status: failed - ${parseResult.reason}",
                    "Usage: connect foundationdb --dir <directory> [--cluster <cluster file>]",
                ),
                isError = true,
            )
            is ParseFoundationOptionsResult.Success -> {
                val outcome = runCatchingNonFatal { connectToFoundationDb(context, parseResult.options) }
                    .getOrElse {
                        return CommandResult(
                            lines = listOf(
                                "Store type: ${StoreType.FOUNDATION_DB.displayName}",
                                "Directory: ${parseResult.options.directoryPath.joinToString("/")}",
                                "Status: failed - ${it.message ?: it::class.simpleName}",
                            ),
                            isError = true,
                        )
                    }
                when (outcome) {
                    is FoundationDbConnectResult.Success -> CommandResult(lines = outcome.lines)
                    is FoundationDbConnectResult.Error -> CommandResult(lines = outcome.lines, isError = true)
                }
            }
        }
    }

    private fun connectToRocksDb(
        context: CommandContext,
        rawDirectory: String,
        syncWal: Boolean = false,
    ): RocksDbConnectResult {
        return when (val resolution = context.environment.resolveDirectory(rawDirectory)) {
            is DirectoryResolution.Failure -> RocksDbConnectResult.Error(
                listOf(
                    "Store type: ${StoreType.ROCKS_DB.displayName}",
                    "Status: failed - ${resolution.message}",
                ),
            )
            is DirectoryResolution.Success -> {
                val normalized = resolution.normalizedPath
                when (val outcome = rocksDbConnector.openRocksDb(normalized, syncWal)) {
                    is RocksDbConnectionOutcome.Success -> {
                        context.state.replaceConnection(outcome.connection)?.close()
                        RocksDbConnectResult.Success(
                            buildList {
                                add("Store type: ${StoreType.ROCKS_DB.displayName}")
                                add("Directory: $normalized")
                                if (syncWal) add("Write-ahead log: sync on commit")
                                add("Status: connected")
                            },
                        )
                    }
                    is RocksDbConnectionOutcome.Error -> RocksDbConnectResult.Error(
                        listOf(
                            "Store type: ${StoreType.ROCKS_DB.displayName}",
                            "Directory: $normalized",
                            "Status: failed - ${outcome.reason}",
                        ),
                    )
                }
            }
        }
    }

    private fun connectToFoundationDb(
        context: CommandContext,
        options: FoundationOptions,
    ): FoundationDbConnectResult {
        val normalizedPath = options.directoryPath

        return when (val outcome = foundationDbConnector.connect(options)) {
            is FoundationDbConnectionOutcome.Success -> {
                context.state.replaceConnection(outcome.connection)?.close()
                FoundationDbConnectResult.Success(
                    listOf(
                        "Store type: ${StoreType.FOUNDATION_DB.displayName}",
                        "Directory: ${normalizedPath.joinToString(separator = "/")}",
                        "Status: connected",
                    ),
                )
            }
            is FoundationDbConnectionOutcome.Error -> FoundationDbConnectResult.Error(
                listOf(
                    "Store type: ${StoreType.FOUNDATION_DB.displayName}",
                    "Directory: ${normalizedPath.joinToString(separator = "/")}",
                    "Status: failed - ${outcome.reason}",
                ),
            )
        }
    }

    private sealed class ParseDirectoryResult {
        data class Success(val rawDirectory: String, val syncWal: Boolean) : ParseDirectoryResult()
        data class Error(val reason: String) : ParseDirectoryResult()
    }

    private sealed class ParseFoundationOptionsResult {
        data class Success(val options: FoundationOptions) : ParseFoundationOptionsResult()
        data class Error(val reason: String) : ParseFoundationOptionsResult()
    }

    private sealed class RocksDbConnectResult {
        data class Success(val lines: List<String>) : RocksDbConnectResult()
        data class Error(val lines: List<String>) : RocksDbConnectResult()
    }

    private sealed class FoundationDbConnectResult {
        data class Success(val lines: List<String>) : FoundationDbConnectResult()
        data class Error(val lines: List<String>) : FoundationDbConnectResult()
    }

    sealed class RocksDbConnectionOutcome {
        data class Success(val connection: RocksDbStoreConnection) : RocksDbConnectionOutcome()
        data class Error(val reason: String) : RocksDbConnectionOutcome()
    }

    sealed class FoundationDbConnectionOutcome {
        data class Success(val connection: FoundationDbStoreConnection) : FoundationDbConnectionOutcome()
        data class Error(val reason: String) : FoundationDbConnectionOutcome()
    }

    data class FoundationOptions(
        val directoryPath: List<String>,
        val clusterFile: String?,
    )

    private fun parseDirectory(arguments: List<String>): ParseDirectoryResult {
        if (arguments.isEmpty()) {
            return ParseDirectoryResult.Error("Directory is required.")
        }

        var directory: String? = null
        var syncWal = false
        var index = 0
        while (index < arguments.size) {
            val token = arguments[index]
            when {
                token == "--sync-wal" -> {
                    if (syncWal) return ParseDirectoryResult.Error("Duplicate --sync-wal option.")
                    syncWal = true
                }
                token.startsWith("--dir=") -> {
                    if (directory != null) {
                        return ParseDirectoryResult.Error("Directory provided multiple times.")
                    }
                    directory = token.substringAfter("=", missingDelimiterValue = "")
                    if (directory.isEmpty()) {
                        return ParseDirectoryResult.Error("`--dir` requires a value.")
                    }
                }
                token == "--dir" -> {
                    if (directory != null) {
                        return ParseDirectoryResult.Error("Directory provided multiple times.")
                    }
                    if (index + 1 >= arguments.size || arguments[index + 1] == "--sync-wal") {
                        return ParseDirectoryResult.Error("`--dir` requires a value.")
                    }
                    directory = arguments[index + 1]
                    index += 1
                }
                token.startsWith("-") -> {
                    return ParseDirectoryResult.Error("Unknown option `$token`.")
                }
                directory == null -> {
                    directory = token
                }
                else -> {
                    return ParseDirectoryResult.Error("Unexpected argument `$token`.")
                }
            }
            index += 1
        }

        val finalDirectory = directory
        return if (finalDirectory == null) {
            ParseDirectoryResult.Error("Directory is required.")
        } else {
            ParseDirectoryResult.Success(finalDirectory, syncWal)
        }
    }

    private fun parseFoundationOptions(arguments: List<String>): ParseFoundationOptionsResult {
        if (arguments.isEmpty()) {
            return ParseFoundationOptionsResult.Error("Directory is required.")
        }

        var directory: String? = null
        var cluster: String? = null
        var index = 0
        while (index < arguments.size) {
            val token = arguments[index]
            when {
                token.startsWith("--dir=") -> {
                    if (directory != null) {
                        return ParseFoundationOptionsResult.Error("Directory provided multiple times.")
                    }
                    directory = token.substringAfter("=", missingDelimiterValue = "")
                    if (directory.isEmpty()) {
                        return ParseFoundationOptionsResult.Error("`--dir` requires a value.")
                    }
                }
                token == "--dir" -> {
                    if (directory != null) {
                        return ParseFoundationOptionsResult.Error("Directory provided multiple times.")
                    }
                    if (index + 1 >= arguments.size) {
                        return ParseFoundationOptionsResult.Error("`--dir` requires a value.")
                    }
                    directory = arguments[++index]
                }
                token.startsWith("--cluster=") -> {
                    if (cluster != null) {
                        return ParseFoundationOptionsResult.Error("Cluster file provided multiple times.")
                    }
                    cluster = token.substringAfter("=", missingDelimiterValue = "")
                }
                token == "--cluster" -> {
                    if (cluster != null) {
                        return ParseFoundationOptionsResult.Error("Cluster file provided multiple times.")
                    }
                    if (index + 1 >= arguments.size) {
                        return ParseFoundationOptionsResult.Error("`--cluster` requires a value.")
                    }
                    cluster = arguments[++index]
                }
                token.startsWith("-") -> {
                    return ParseFoundationOptionsResult.Error("Unknown option `$token`.")
                }
                directory == null -> directory = token
                else -> return ParseFoundationOptionsResult.Error("Unexpected argument `$token`.")
            }
            index += 1
        }

        val finalDirectory = directory
        val dirParts = finalDirectory?.split('/')?.filter { it.isNotEmpty() }
        return if (finalDirectory.isNullOrBlank() || dirParts.isNullOrEmpty()) {
            ParseFoundationOptionsResult.Error("Directory is required.")
        } else if (cluster != null && cluster.isBlank()) {
            ParseFoundationOptionsResult.Error("Cluster file cannot be blank.")
        } else {
            ParseFoundationOptionsResult.Success(
                FoundationOptions(
                    directoryPath = dirParts,
                    clusterFile = cluster ?: defaultFoundationDbClusterFile(),
                ),
            )
        }
    }

    private inner class StoreSelectionInteraction(
        private val context: CommandContext,
    ) : CliInteraction by OptionSelectorInteraction(
        options = listOf(
            Option(StoreType.ROCKS_DB, "RocksDB (embedded, local directory)"),
            Option(StoreType.FOUNDATION_DB, "FoundationDB (cluster file + directory path)"),
        ),
        promptLabel = "store> ",
        introLines = listOf("Select store type (use up/down arrows and press Enter):"),
        onSelection = { option ->
            when (option.value) {
                StoreType.ROCKS_DB -> InteractionResult.Continue(
                    next = RocksDbDirectoryInteraction(context),
                    lines = listOf("Selected RocksDB. Provide a directory path."),
                )
                StoreType.FOUNDATION_DB -> InteractionResult.Continue(
                    next = FoundationDbDirectoryInteraction(context),
                    lines = listOf("Selected FoundationDB. Provide a directory path (e.g. maryk/app/store)."),
                )
            }
        },
        onCancel = {
            InteractionResult.Complete(listOf("Connect command cancelled."))
        },
        resolveSelection = { input, currentIndex, _ ->
            val normalized = input.lowercase()
            when {
                normalized.isEmpty() -> Selection.Select(currentIndex)
                normalized in listOf("1", "rocksdb", "rocks", "r") -> Selection.Select(0)
                normalized in listOf("2", "foundationdb", "fdb") -> Selection.Select(1)
                normalized == "cancel" -> Selection.Cancel()
                else -> Selection.Error("Unrecognized choice `$input`. Use arrow keys or enter a number.")
            }
        },
    )
    {
        override val allowViewerOnComplete: Boolean = false
    }

    private inner class RocksDbDirectoryInteraction(
        private val context: CommandContext,
    ) : CliInteraction {
        override val allowViewerOnComplete: Boolean = false
        override val promptLabel: String = "dir> "
        override val introLines: List<String> = listOf(
            "Enter the RocksDB store directory path:",
            "Type `cancel` to abort.",
        )

        override fun onInput(input: String): InteractionResult {
            if (input.equals("cancel", ignoreCase = true)) {
                return InteractionResult.Complete(
                    listOf("Connect command cancelled."),
                )
            }
            if (input.isBlank()) {
                return InteractionResult.Stay(
                    listOf("Directory is required."),
                )
            }

            return when (val result = connectToRocksDb(context, input)) {
                is RocksDbConnectResult.Success -> InteractionResult.Complete(result.lines)
                is RocksDbConnectResult.Error -> InteractionResult.Stay(result.lines)
            }
        }
    }

    private inner class FoundationDbDirectoryInteraction(
        private val context: CommandContext,
    ) : CliInteraction {
        override val allowViewerOnComplete: Boolean = false
        override val promptLabel: String = "dir> "
        override val introLines: List<String> = listOf(
            "Enter the FoundationDB directory path (slash-separated).",
            "To specify a cluster file, use `connect foundationdb --dir <directory> --cluster <path>`.",
            "Type `cancel` to abort.",
        )

        override fun onInput(input: String): InteractionResult {
            if (input.equals("cancel", ignoreCase = true)) {
                return InteractionResult.Complete(listOf("Connect command cancelled."))
            }
            return when (val parseResult = parseFoundationOptions(listOf("--dir", input))) {
                is ParseFoundationOptionsResult.Error -> InteractionResult.Stay(listOf(parseResult.reason))
                is ParseFoundationOptionsResult.Success -> when (
                    val result = connectToFoundationDb(context, parseResult.options)
                ) {
                    is FoundationDbConnectResult.Success -> InteractionResult.Complete(result.lines)
                    is FoundationDbConnectResult.Error -> InteractionResult.Stay(result.lines)
                }
            }
        }
    }
}

internal fun defaultFoundationDbClusterFile(): String? {
    val configuredPath = readEnvironmentVariable("FDB_CLUSTER_FILE")?.takeIf { it.isNotBlank() }
    if (configuredPath != null) return configuredPath
    val repositoryClusterFile = "store/foundationdb/fdb.cluster"
    return repositoryClusterFile.takeIf { File.size(it) != null }
}

fun interface RocksDbConnector {
    fun connect(path: String): ConnectCommand.RocksDbConnectionOutcome

    /** A connector that cannot request a log sync must not silently open in default mode. */
    fun connectWithSyncWal(path: String): ConnectCommand.RocksDbConnectionOutcome =
        ConnectCommand.RocksDbConnectionOutcome.Error("This connector does not support --sync-wal.")
}

internal fun RocksDbConnector.openRocksDb(path: String, syncWal: Boolean) =
    if (syncWal) connectWithSyncWal(path) else connect(path)

object DefaultRocksDbConnector : RocksDbConnector {
    override fun connect(path: String) = open(path, RocksDBWriteDurability.AsyncWal)

    override fun connectWithSyncWal(path: String) = open(path, RocksDBWriteDurability.SyncWal)

    private fun open(path: String, durability: RocksDBWriteDurability): ConnectCommand.RocksDbConnectionOutcome {
        return recoverNonFatal(
            block = {
                val catalog = inspectStoredRocksDbCatalog(path)
                val modelsById = catalog.modelsById
                require(modelsById.isNotEmpty()) {
                    "No stored models found in RocksDB at `$path`. Check the directory path or seed data first."
                }
                val keepHistory = usesLayoutOption(modelsById.keys, catalog.modelsWithFullHistory, "retained history")
                val keepUpdateIndex = usesLayoutOption(modelsById.keys, catalog.modelsWithUpdateHistoryIndex, "the update-history index")
                val dataStore = runBlocking {
                    RocksDBDataStore.open(
                        writeDurability = durability,
                        keepAllVersions = keepHistory,
                        keepUpdateHistoryIndex = keepUpdateIndex,
                        relativePath = path,
                        dataModelsById = modelsById,
                    )
                }

                ConnectCommand.RocksDbConnectionOutcome.Success(
                    RocksDbStoreConnection(
                        directory = path,
                        dataStore = dataStore,
                    ),
                )
            },
            recover = { e ->
                ConnectCommand.RocksDbConnectionOutcome.Error(
                    reason = e.message ?: e::class.simpleName ?: "Unknown error",
                )
            }
        )
    }

    private fun usesLayoutOption(models: Set<UInt>, enabled: Set<UInt>, feature: String): Boolean {
        require(enabled.isEmpty() || enabled == models) {
            "RocksDB models have different settings for $feature. Use a store with a consistent layout."
        }
        return enabled.isNotEmpty()
    }
}

fun interface FoundationDbConnector {
    fun connect(options: ConnectCommand.FoundationOptions): ConnectCommand.FoundationDbConnectionOutcome
}

object DefaultFoundationDbConnector : FoundationDbConnector {
    override fun connect(options: ConnectCommand.FoundationOptions): ConnectCommand.FoundationDbConnectionOutcome {
        return try {
            val modelsById = runBlocking {
                readStoredModelDefinitionsFromDirectory(
                    fdbClusterFilePath = options.clusterFile,
                    directoryPath = options.directoryPath,
                )
            }

            val effectiveModels = modelsById.ifEmpty {
                val dir = options.directoryPath.joinToString("/")
                val cluster = options.clusterFile ?: "default cluster"
                return ConnectCommand.FoundationDbConnectionOutcome.Error(
                    reason = "No stored models found at directory `$dir` on $cluster. Check the directory path (e.g., maryk/test/runner) or seed data first.",
                )
            }

            val dataStore = runBlocking {
                FoundationDBDataStore.openExisting(
                    fdbClusterFilePath = options.clusterFile,
                    directoryPath = options.directoryPath,
                    dataModelsById = effectiveModels,
                )
            }

            ConnectCommand.FoundationDbConnectionOutcome.Success(
                FoundationDbStoreConnection(
                    directoryPath = options.directoryPath,
                    clusterFilePath = options.clusterFile,
                    dataStore = dataStore,
                ),
            )
        } catch (_: TimeoutCancellationException) {
            ConnectCommand.FoundationDbConnectionOutcome.Error(
                reason = "Timed out connecting to FoundationDB. Check the cluster file and cluster availability.",
            )
        } catch (t: Throwable) {
            val looksLikeMissingLib = t::class.simpleName == "UnsatisfiedLinkError" ||
                (t.message?.contains("fdb_c", ignoreCase = true) == true)
            val reason = if (looksLikeMissingLib) {
                "FoundationDB native client (libfdb_c) is missing. Install with store/foundationdb/scripts/install-foundationdb.sh or install FoundationDB system-wide."
            } else {
                t.rethrowIfFatal()
                t.message ?: t::class.simpleName ?: "Unknown error"
            }
            ConnectCommand.FoundationDbConnectionOutcome.Error(
                reason = reason,
            )
        }
    }
}
