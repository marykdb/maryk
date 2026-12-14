package maryk.datastore.shared.migration

import maryk.core.exceptions.StorageException
import maryk.core.models.migration.MigrationAuditEvent
import kotlin.text.CharacterCodingException

/** Reading and appending must agree on the original text, even when retention trims old lines. */
private fun ByteArray.migrationAuditLines(): Sequence<String> = try {
    // A missing key represents an empty log. A stored value must contain a complete event.
    val text = decodeToString(throwOnInvalidSequence = true)
    when {
        text.endsWith("\r\n") -> text.dropLast(2)
        text.endsWith('\n') -> text.dropLast(1)
        else -> text
    }.lineSequence()
} catch (error: CharacterCodingException) {
    throw StorageException("Invalid UTF-8 in migration audit log", error)
}

private fun String.requireAuditEvent(modelId: UInt): MigrationAuditEvent {
    val event = MigrationAuditEvent.fromPersistedLine(this)
        ?: throw StorageException("Malformed migration audit event for model $modelId")
    if (event.modelId != modelId) throw StorageException("Migration audit event belongs to a different model")
    return event
}

/** Validate even entries about to expire, preserving the original lines for retained events. */
fun ByteArray.migrationAuditLines(modelId: UInt): Sequence<String> =
    migrationAuditLines().onEach { it.requireAuditEvent(modelId) }

/** An incomplete audit history must not appear to be a successful read. */
fun ByteArray.readMigrationAuditEvents(modelId: UInt, limit: Int): List<MigrationAuditEvent> {
    val events = ArrayDeque<MigrationAuditEvent>()
    for (line in migrationAuditLines()) {
        val event = line.requireAuditEvent(modelId)
        if (limit <= 0) continue
        if (events.size == limit) events.removeFirst()
        events.addLast(event)
    }
    return events.toList()
}
