package maryk.core.models.migration

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationStateTest {
    private val unpairedSurrogate = charArrayOf(Char.MIN_HIGH_SURROGATE).concatToString()

    @Test
    fun migrationStateEqualityUsesCursorContent() {
        val left = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Partial,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
            cursor = byteArrayOf(1, 2, 3),
            message = "resume",
        )
        val right = left.copy(cursor = byteArrayOf(1, 2, 3))

        assertEquals(left, right)
        assertEquals(left.hashCode(), right.hashCode())
    }

    @Test
    fun migrationOutcomeEqualityUsesCursorContent() {
        assertEquals(
            MigrationOutcome.Partial(byteArrayOf(1, 2, 3), "resume"),
            MigrationOutcome.Partial(byteArrayOf(1, 2, 3), "resume"),
        )
        assertEquals(
            MigrationOutcome.Retry(byteArrayOf(1, 2, 3), "retry", 10),
            MigrationOutcome.Retry(byteArrayOf(1, 2, 3), "retry", 10),
        )
    }

    @Test
    fun roundTripStateEncoding() {
        val state = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Partial,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
            cursor = byteArrayOf(1, 2, 3),
            message = "resume from cursor",
        )

        val decoded = MigrationState.fromPersistedBytes(state.toPersistedBytes())
        assertEquals(state, decoded)
        assertNotNull(decoded)
        assertContentEquals(state.cursor, decoded.cursor)
    }

    @Test
    fun decodesStateWithoutOptionalFields() {
        val state = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Running,
            attempt = 3u,
            fromVersion = null,
            toVersion = "2.0.0",
        )

        assertEquals(state, MigrationState.fromPersistedBytes(state.toPersistedBytes()))
    }

    @Test
    fun corruptPersistedStateReturnsNull() {
        fun stateWith(line: String) = """
            |v=1
            |migrationId=Person:1.0.0->2.0.0
            |phase=Backfill
            |status=Running
            |attempt=3
            |from=1.0.0
            |to=2.0.0
            |cursor=
            |message=
            |$line
        """.trimMargin().encodeToByteArray()

        assertNull(MigrationState.fromPersistedBytes(stateWith("phase=Unknown")))
        assertNull(MigrationState.fromPersistedBytes(stateWith("status=Unknown")))
        assertNull(MigrationState.fromPersistedBytes(stateWith("attempt=invalid")))
        assertNull(MigrationState.fromPersistedBytes(stateWith("cursor=!")))
        assertNull(MigrationState.fromPersistedBytes(stateWith("message=!")))
    }

    @Test
    fun nullableStateDecoderRejectsAmbiguousAndDamagedFields() {
        val state = MigrationState("Person", MigrationPhase.Backfill, MigrationStateStatus.Running, 3u, null, "2")
        val text = state.toPersistedBytes().decodeToString()
        assertNull(MigrationState.fromPersistedBytes("$text\nattempt=4".encodeToByteArray()))
        assertNull(MigrationState.fromPersistedBytes("$text\ntruncated".encodeToByteArray()))
        val damaged = text.encodeToByteArray().also { it[text.indexOf("Person")] = 0xff.toByte() }
        assertNull(MigrationState.fromPersistedBytes(damaged))
        assertEquals(state, MigrationState.fromPersistedBytes(text.substringBefore("\ncursor=").encodeToByteArray()))
    }

    @Test
    fun stateWriterRejectsUnrepresentableTextBeforePersistence() {
        val state = MigrationState("Person", MigrationPhase.Backfill, MigrationStateStatus.Running, 3u, null, "2")
        assertFailsWith<MigrationException> { state.copy(migrationId = "Person\nother").toPersistedBytes() }
        assertFailsWith<MigrationException> { state.copy(toVersion = "2\r3").toPersistedBytes() }
        assertFailsWith<MigrationException> { state.copy(message = unpairedSurrogate).toPersistedBytes() }
        val multiline = state.copy(message = "first\nsecond")
        assertEquals(multiline, MigrationState.requireFromPersistedBytes(multiline.toPersistedBytes()))
    }

    @Test
    fun strictStateDecoderRejectsMalformedAndLegacyState() {
        val validState = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Running,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
        ).toPersistedBytes().decodeToString()

        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes("v=1\nmigrationId=Person:1.0.0->2.0.0".encodeToByteArray())
        }
        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes("migrationId=Person:1.0.0->2.0.0".encodeToByteArray())
        }
        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes("$validState\ninvalid".encodeToByteArray())
        }
        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes("$validState\nmigrationId=Person:1.0.0->2.0.0".encodeToByteArray())
        }
    }

    @Test
    fun strictStateDecoderRejectsInvalidUtf8AndOversizedFields() {
        val validState = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Running,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
        ).toPersistedBytes()
        val invalidUtf8 = validState.copyOf().also { bytes ->
            bytes[bytes.indexOf('P'.code.toByte())] = 0xC3.toByte()
        }

        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes(invalidUtf8)
        }
        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes(
                MigrationState(
                    migrationId = "x".repeat(5 * 1024),
                    phase = MigrationPhase.Backfill,
                    status = MigrationStateStatus.Running,
                    attempt = 3u,
                    fromVersion = "1.0.0",
                    toVersion = "2.0.0",
                ).toPersistedBytes()
            )
        }
    }

    @Test
    fun strictStateDecoderRejectsInvalidUtf8Message() {
        val state = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Running,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
        )
        val invalidMessage = state.toPersistedBytes()
            .decodeToString()
            .replace("message=", "message=ww==")
            .encodeToByteArray()

        assertFailsWith<MigrationException> {
            MigrationState.requireFromPersistedBytes(invalidMessage)
        }
    }

    @Test
    fun stateEncodingEnforcesTheSameMessageLimitAsStrictDecoding() {
        val atLimit = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Running,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
            message = "x".repeat(3_072),
        )

        assertEquals(atLimit, MigrationState.requireFromPersistedBytes(atLimit.toPersistedBytes()))
        assertFailsWith<MigrationException> {
            atLimit.copy(message = "x".repeat(3_073)).toPersistedBytes()
        }
    }

    @Test
    fun resumeStateRequiresMatchingMigrationIdentity() {
        val state = MigrationState(
            migrationId = "Person:1.0.0->2.0.0",
            phase = MigrationPhase.Backfill,
            status = MigrationStateStatus.Partial,
            attempt = 3u,
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
            cursor = byteArrayOf(1, 2, 3),
        )

        state.requireMatchingMigration(
            migrationId = "Person:1.0.0->2.0.0",
            fromVersion = "1.0.0",
            toVersion = "2.0.0",
        )

        assertFailsWith<MigrationException> {
            state.requireMatchingMigration(
                migrationId = "Person:2.0.0->3.0.0",
                fromVersion = "2.0.0",
                toVersion = "3.0.0",
            )
        }
        assertFailsWith<MigrationException> {
            state.requireMatchingMigration(
                migrationId = "Person:1.0.0->2.0.0",
                fromVersion = "0.9.0",
                toVersion = "2.0.0",
            )
        }
        assertFailsWith<MigrationException> {
            state.requireMatchingMigration(
                migrationId = "Person:1.0.0->2.0.0",
                fromVersion = "1.0.0",
                toVersion = "2.1.0",
            )
        }
    }

    @Test
    fun corruptPersistedAuditEventReturnsNull() {
        val event = MigrationAuditEvent(
            timestampMs = 1L,
            modelId = 1u,
            migrationId = "Person:1.0.0->2.0.0",
            type = MigrationAuditEventType.PhaseStarted,
            phase = MigrationPhase.Backfill,
            attempt = 2u,
            message = "started",
        )
        val line = event.toPersistedLine()

        assertEquals(event, MigrationAuditEvent.fromPersistedLine(line))
        assertNull(MigrationAuditEvent.fromPersistedLine("$line;model=2"))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.substringBefore(";message=")))
        assertNull(MigrationAuditEvent.fromPersistedLine("$line;extra=value"))
        assertNull(MigrationAuditEvent.fromPersistedLine("$line;truncated"))
        assertFailsWith<MigrationException> { event.copy(message = unpairedSurrogate).toPersistedLine() }
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace("type=PhaseStarted", "type=Unknown")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace("phase=Backfill", "phase=Unknown")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace("attempt=2", "attempt=invalid")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace(Regex("migration=[^;]+"), "migration=!")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace(Regex("message=[^;]+"), "message=!")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace(Regex("migration=[^;]+"), "migration=_w")))
        assertNull(MigrationAuditEvent.fromPersistedLine(line.replace(Regex("message=[^;]+"), "message=_w")))
    }

    @Test
    fun phaseTransitionsAndCounts() {
        assertEquals(MigrationPhase.Contract, MigrationPhase.Verify.nextRuntimePhaseOrNull())
        assertEquals(null, MigrationPhase.Contract.nextRuntimePhaseOrNull())

        assertTrue(MigrationPhase.Expand.canTransitionTo(MigrationPhase.Backfill))
        assertTrue(MigrationPhase.Backfill.canTransitionTo(MigrationPhase.Verify))
        assertTrue(MigrationPhase.Verify.canTransitionTo(MigrationPhase.Contract))
        assertFalse(MigrationPhase.Expand.canTransitionTo(MigrationPhase.Contract))

        assertEquals(4, MigrationPhase.Expand.remainingRuntimePhaseCount())
        assertEquals(3, MigrationPhase.Backfill.remainingRuntimePhaseCount())
        assertEquals(2, MigrationPhase.Verify.remainingRuntimePhaseCount())
        assertEquals(1, MigrationPhase.Contract.remainingRuntimePhaseCount())
    }
}
