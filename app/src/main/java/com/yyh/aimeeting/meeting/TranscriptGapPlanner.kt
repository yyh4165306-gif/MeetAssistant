package com.yyh.aimeeting.meeting

/**
 * Pure helpers for planning transcription over the parts of a recording that live transcription
 * could not cover (queue overflow, engine failure, process death or finish timeout).
 */
object TranscriptGapPlanner {

    /** Clamps [ranges] to `[0, durationMs]`, sorts them and merges overlaps/adjacent ranges. */
    fun mergeRanges(ranges: List<AudioRange>, durationMs: Long): List<AudioRange> {
        val duration = durationMs.coerceAtLeast(0L)
        if (duration <= 0L) return emptyList()
        val clamped = ranges
            .mapNotNull { range ->
                val start = range.startMs.coerceIn(0L, duration)
                val end = range.endMs.coerceIn(start, duration)
                if (end > start) AudioRange(start, end) else null
            }
            .sortedBy { it.startMs }
        val merged = ArrayList<AudioRange>(clamped.size)
        for (range in clamped) {
            val last = merged.lastOrNull()
            if (last != null && range.startMs <= last.endMs) {
                if (range.endMs > last.endMs) {
                    merged[merged.lastIndex] = last.copy(endMs = range.endMs)
                }
            } else {
                merged += range
            }
        }
        return merged
    }

    /**
     * Turns the missing audio ranges into diarization turns so the offline recognizer only decodes
     * the uncovered parts. When diarization has no turns, each range is assigned speaker 1.
     */
    fun turnsForMissingRanges(
        missingRanges: List<AudioRange>,
        turns: List<DiarizationTurn>,
        durationMs: Long,
    ): List<DiarizationTurn> {
        val duration = durationMs.coerceAtLeast(0L)
        val merged = mergeRanges(missingRanges, duration)
        if (merged.isEmpty()) return emptyList()
        val validTurns = turns
            .mapNotNull { turn ->
                val start = turn.startMs.coerceIn(0L, duration)
                val end = turn.endMs.coerceIn(start, duration)
                if (end > start) turn.copy(startMs = start, endMs = end) else null
            }
            .sortedBy { it.startMs }
        if (validTurns.isEmpty()) {
            return merged.map { range ->
                DiarizationTurn(
                    startMs = range.startMs,
                    endMs = range.endMs,
                    speakerId = SINGLE_SPEAKER_ID,
                )
            }
        }
        val result = ArrayList<DiarizationTurn>()
        for (range in merged) {
            for (turn in validTurns) {
                if (turn.endMs <= range.startMs) continue
                if (turn.startMs >= range.endMs) break
                val start = maxOf(range.startMs, turn.startMs)
                val end = minOf(range.endMs, turn.endMs)
                if (end > start) {
                    result += turn.copy(startMs = start, endMs = end)
                }
            }
        }
        return result.sortedBy { it.startMs }
    }

    private const val SINGLE_SPEAKER_ID = 1
}
