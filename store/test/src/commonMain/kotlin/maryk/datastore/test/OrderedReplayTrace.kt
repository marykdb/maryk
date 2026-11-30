package maryk.datastore.test

import kotlin.random.Random

internal enum class ReplayEditKind(val code: Char) {
    Rank('r'), ToggleMembership('m'), Recreate('d'), Append('a'),
}

internal data class ReplayEdit(val kind: ReplayEditKind, val key: Int, val argument: Int) {
    fun encode() = "${kind.code}$key:$argument"
}

internal data class OrderedReplayTrace(
    val seed: Int,
    val cutAfterRows: Int,
    val beforeOpening: List<ReplayEdit>,
    val atCut: List<ReplayEdit>,
) {
    fun encode() = listOf(seed.toString(), cutAfterRows.toString(), beforeOpening.encode(), atCut.encode()).joinToString("/")

    private fun List<ReplayEdit>.encode() = if (isEmpty()) "-" else joinToString(",") { it.encode() }

    companion object {
        fun generate(seed: Int): OrderedReplayTrace {
            val random = Random(seed)
            fun edit(kind: ReplayEditKind) = ReplayEdit(kind, random.nextInt(4), random.nextInt(6))
            val beforeOpening = ReplayEditKind.entries.shuffled(random).map(::edit) +
                List(4) { edit(ReplayEditKind.entries.random(random)) }
            val atCut = List(3) { edit(ReplayEditKind.entries.random(random)) }
            return OrderedReplayTrace(seed, (seed.toUInt() % 3u).toInt(), beforeOpening, atCut)
        }

        fun decode(encoded: String): OrderedReplayTrace {
            val parts = encoded.split('/')
            require(parts.size == 4) { "Expected seed/cut/before/at-cut replay token" }
            return OrderedReplayTrace(parts[0].toInt(), parts[1].toInt().also { require(it in 0..2) },
                decodeEdits(parts[2]), decodeEdits(parts[3]))
        }

        private fun decodeEdits(encoded: String): List<ReplayEdit> {
            if (encoded == "-") return emptyList()
            return encoded.split(',').map { edit ->
                val (command, argument) = edit.split(':')
                require(command.length == 2)
                val kind = ReplayEditKind.entries.single { it.code == command[0] }
                ReplayEdit(kind, command[1].digitToInt().also { require(it in 0..3) },
                    argument.toInt().also { require(it in 0..5) })
            }
        }
    }
}

/** Try larger command deletions first, then every single deletion and an earlier cut. */
internal suspend fun minimizeOrderedReplayTrace(
    original: OrderedReplayTrace,
    canAttempt: () -> Boolean = { true },
    reproduce: suspend (OrderedReplayTrace) -> Boolean,
): OrderedReplayTrace {
    var best = original
    while (true) {
        var reduced = false
        for (candidate in best.reductions()) {
            if (!canAttempt()) return best
            if (!reproduce(candidate)) continue
            best = candidate
            reduced = true
            break
        }
        if (!reduced) return best
    }
}

private fun OrderedReplayTrace.reductions() = sequence {
    for (size in maxOf(beforeOpening.size, atCut.size) downTo 1) {
        for (start in 0..beforeOpening.size - size) {
            yield(copy(beforeOpening = beforeOpening.take(start) + beforeOpening.drop(start + size)))
        }
        for (start in 0..atCut.size - size) {
            yield(copy(atCut = atCut.take(start) + atCut.drop(start + size)))
        }
    }
    for (cut in 0 until cutAfterRows) yield(copy(cutAfterRows = cut))
}
