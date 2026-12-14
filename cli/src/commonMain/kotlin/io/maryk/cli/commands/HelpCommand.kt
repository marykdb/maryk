package io.maryk.cli.commands

/**
 * Lists the available commands and their descriptions.
 */
class HelpCommand : Command {
    override val name: String = "help"
    override val description: String = "Show available commands."

    override fun execute(context: CommandContext, arguments: List<String>): CommandResult {
        val commands = context.registry.list()
            .sortedBy { it.name }

        if (arguments.isNotEmpty()) {
            val target = arguments.first().lowercase()
            val known = commands.firstOrNull { it.name == target }
            val help = helpFor(target)
            if (known == null || help == null) {
                val longestName = commands.maxOfOrNull { it.name.length } ?: 4
                val lines = buildList {
                    add("Unknown command `$target`.")
                    add("Available commands:")
                    commands.forEach { command ->
                        val paddedName = command.name.padEnd(longestName)
                        add("  $paddedName  ${command.description}")
                    }
                    add("Use `help <command>` for details.")
                }
                return CommandResult(lines = lines, isError = true)
            }
            return CommandResult(lines = help)
        }

        val longestName = commands.maxOfOrNull { it.name.length } ?: 4
        val lines = buildList {
            add("Available commands:")
            commands.forEach { command ->
                val paddedName = command.name.padEnd(longestName)
                add("  $paddedName  ${command.description}")
            }
            add("Use `help <command>` for details.")
        }

        return CommandResult(lines = lines)
    }

    private fun helpFor(command: String): List<String>? {
        return when (command) {
            "help" -> listOf(
                "help [command]",
                "Show available commands, or detailed help for a specific command.",
                "Example: help scan",
            )
            "connect" -> listOf(
                "connect <store> [options]",
                "Connect to a store (rocksdb or foundationdb).",
                "Usage:",
                "  connect rocksdb --dir <directory> [--sync-wal]",
                "  connect foundationdb --dir <directory> [--cluster <cluster file>]",
                "Notes:",
                "  - --sync-wal asks RocksDB to sync the write-ahead log before confirming each commit.",
                "  - Run `connect` without arguments to use the interactive setup.",
            )
            "serve" -> listOf(
                "serve <store> [options]",
                "Serve a local store over HTTP.",
                "Usage:",
                "  serve rocksdb --dir <directory> [--sync-wal] [--host <host>] [--port <port>] [--bearer-token-env <name>|--bearer-token-file <path>|--bearer-token-stdin]",
                "  serve foundationdb --dir <directory> [--cluster <cluster file>] [--host <host>] [--port <port>] [--bearer-token-env <name>|--bearer-token-file <path>|--bearer-token-stdin]",
                "  serve --config <file>",
                "Notes:",
                "  - Use --sync-wal or sync-wal=true to require a synced RocksDB log on commit.",
                "  - Config files support key/value (`key=value`) and YAML-style (`key: value`) entries.",
                "  - Pipe a token to `maryk --exec` for `--bearer-token-stdin`. Use a file or environment variable in the interactive CLI.",
                "  - Non-loopback plaintext binds require --allow-insecure-remote-binding, even with bearer authentication.",
                "  - Use TLS termination or SSH tunneling to encrypt remote traffic.",
            )
            "disconnect" -> listOf(
                "disconnect",
                "Close the current store connection.",
            )
            "list" -> listOf(
                "list",
                "List available data models in the connected store.",
            )
            "model" -> listOf(
                "model [--with-deps] [--key-index-format] [<name|id>]",
                "model --all [--with-deps] [--key-index-format]",
                "Render model definitions in YAML.",
                "Options:",
                "  --with-deps          Include dependent definitions.",
                "  --key-index-format   Include key/index format details.",
                "  --all                Render all models in the store.",
                "Notes:",
                "  - `--all` cannot be combined with a model name or id.",
                "  - Use `save` in the viewer to export YAML/JSON/PROTO, or Kotlin output with --kotlin --package.",
            )
            "add" -> listOf(
                "add <model> <file> [--yaml|--json|--proto] [--meta] [--key <base64>]",
                "Add a new record from a file.",
                "Options:",
                "  --yaml|--json|--proto  Input format (default: --yaml).",
                "  --legacy-proto-schema <yaml>  Original model definitions for a legacy Protobuf file.",
                "  --meta                 Load metadata file saved via `save --meta`.",
                "  --key <base64>          Provide an explicit key for the new record.",
                "Notes:",
                "  - YAML/JSON files can contain a list of objects to add multiple records.",
                "  - With `maryk --exec`, use `-` as the file path to read from stdin.",
                "  - If --key is omitted, the key is derived from values (UUIDv4/UUIDv7 keys generate a new key).",
                "  - When --meta is used, --key must match the metadata key.",
            )
            "get" -> listOf(
                "get <model> <key> [--include-deleted] [subcommand ...]",
                "Fetch a record by key and show it in YAML, or run a subcommand inline.",
                "Subcommands:",
                "  save <dir> [--yaml|--json|--proto] [--meta] [--legacy-direct]",
                "  load <file> [--yaml|--json|--proto] [--if-version <n>] [--meta] [--legacy-proto-schema <yaml>]",
                "  set <ref> <value> [--if-version <n>]",
                "  unset <ref> [--if-version <n>]",
                "  append <ref> <value> [--if-version <n>]",
                "  remove <ref> <value> [--if-version <n>]",
                "  delete [--hard] [--if-version <n>]",
                "  undelete [--if-version <n>]",
                "Notes:",
                "  - Values are parsed as Maryk YAML scalars for the referenced type.",
                "  - `append`/`remove` only support list or set references.",
                "  - With `maryk --exec`, `load -` reads from stdin.",
                "  - Edits and deletions check the fetched revision. Use `--if-version` to specify another revision.",
                "  - Use `--include-deleted` to access soft-deleted records.",
            )
            "changes" -> listOf(
                "changes <model> <key> [--from-version <n>] [--to-version <n>] [--limit <n>] [--include-deleted]",
                "Show versioned changes for a record.",
                "Options:",
                "  --from-version <n>  Start version (inclusive, default 0).",
                "  --to-version <n>    End version (inclusive).",
                "  --limit <n>         Stored versions per property, from 1 to 1000 (default 1000).",
                "  --include-deleted   Include soft-deleted records.",
            )
            "undelete" -> listOf(
                "undelete <model> <key> [--if-version <n>]",
                "Restore a soft-deleted record.",
            )
            "sql" -> listOf(
                "sql [options] SELECT ...",
                "sql [options] --file <path>",
                "sql [options] -- <SQL> (for SQL beginning with a -- comment)",
                "Run SQL on the connected store. Use --write for bounded mutations. SQL quotes and comments are preserved.",
                "Options: --write, --snapshot, --to-version <n>, --include-deleted, --no-table-scan",
                "Transactions: sql --write BEGIN; sql --write COMMIT/ROLLBACK; SAVEPOINT and RELEASE are supported interactively.",
                "Use SQL for record access at the sql> prompt until the transaction ends.",
                "Recovery: sql --resolve-commit resolves an uncertain write in the interactive session.",
                "Limits: 10,000 result rows, 8 MiB buffered data, 64 KiB query files.",
                "Example: sql SELECT category, SUM(amount) FROM Invoice GROUP BY category",
            )
            "scan" -> listOf(
                "scan <model> [options]",
                "Scan records and browse results.",
                "Options:",
                "  --start-key <base64>",
                "  --limit <n>",
                "  --include-start | --exclude-start",
                "  --to-version <n>",
                "  --include-deleted",
                "  --where <expr>",
                "  --order <ref,...>",
                "  --select <ref,...>",
                "  --show <ref,...>",
                "  --max-chars <n>",
                "Viewer commands:",
                "  get | show <refs> | filter <expr> | save | load | delete | close",
                "Notes:",
                "  - Historical scans are read-only. Opening and saving a record use the selected version.",
                "  - Filter expressions use Maryk YAML tags (e.g. \"!Equals { field: value }\").",
                "  - For performance, use --order on indexed properties.",
            )
            "migrations" -> listOf(
                "migrations [status]",
                "migrations pause <model>",
                "migrations resume <model>",
                "migrations cancel <model> [reason]",
                "Inspect progress and metrics or control a managed migration.",
            )
            else -> null
        }
    }
}
