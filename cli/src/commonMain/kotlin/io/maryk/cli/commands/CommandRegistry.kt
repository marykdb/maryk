package io.maryk.cli.commands

import io.maryk.cli.CliEnvironment
import io.maryk.cli.CliState

/**
 * Central registry for available CLI commands.
 */
class CommandRegistry(
    internal val state: CliState,
    internal val environment: CliEnvironment,
) {
    private val commands = linkedMapOf<String, Command>()

    fun register(command: Command): CommandRegistry {
        commands[command.name] = command
        return this
    }

    fun list(): List<Command> = commands.values.toList()

    fun execute(commandName: String, arguments: List<String>): CommandResult {
        val command = commands[commandName]
        return if (command != null) {
            if (commandName in SQL_ISOLATED_COMMANDS ||
                commandName == "migrations" && arguments.firstOrNull()?.lowercase() in MIGRATION_MUTATIONS
            ) {
                state.sqlRecordAccessRestriction()?.let { return CommandResult(listOf(it), isError = true) }
            }
            val context = CommandContext(this, state, environment)
            command.execute(context, arguments)
        } else {
            CommandResult(
                lines = listOf(
                    "Unknown command `$commandName`.",
                    "Type `help` to see the list of available commands.",
                ),
                isError = true,
            )
        }
    }
}

private val SQL_ISOLATED_COMMANDS = setOf("add", "changes", "get", "scan", "serve", "undelete")
private val MIGRATION_MUTATIONS = setOf("pause", "resume", "cancel")

fun CommandRegistry.registerAll(vararg commands: Command): CommandRegistry = apply {
    commands.forEach { register(it) }
}
