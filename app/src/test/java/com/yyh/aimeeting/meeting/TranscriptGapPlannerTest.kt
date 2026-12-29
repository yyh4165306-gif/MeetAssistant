package com.yyh.aimeeting.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptGapPlannerTest {

    @Test
    fun `mergeRanges clamps sorts and merges overlapping or adjacent ranges`() {
        val merged = TranscriptGapPlanner.mergeRanges(
            listOf(
                AudioRange(4_000L, 5_000L),
                AudioRange(-500L, 1_000L),
                AudioRange(900L, 2_000L),
                AudioRange(5_000L, 6_000L),
                AudioRange(8_000L, 20_000L),
                AudioRange(7_000L, 7_000L),
            ),
            durationMs = 10_000L,
        )

        assertEquals(
            listOf(
                AudioRange(0L, 2_000L),
                AudioRange(4_000L, 6_000L),
                AudioRange(8_000L, 10_000L),
            ),
            merged,
        )
    }

    @Test
    fun `mergeRanges returns empty for empty or zero duration recordings`() {
        assertTrue(TranscriptGapPlanner.mergeRanges(listOf(AudioRange(0L, 1_000L)), 0L).isEmpty())
        assertTrue(TranscriptGapPlanner.mergeRanges(emptyList(), 10_000L).isEmpty())
    }

    @Test
    fun `missingRangesFor includes dropped ranges and the unprocessed tail`() {
        val snapshot = LiveTranscriptSnapshot(
            segments = listOf(TranscriptSegment("live_0", 0L, 1_000L, "你好")),
            missingRanges = listOf(AudioRange(1_000L, 2_000L), AudioRange(1_500L, 2_500L)),
            processedUntilMs = 6_000L,
            lastOfferedEndMs = 8_000L,
            complete = false,
        )

        val missing = snapshot.missingRangesFor(10_000L)

        assertEquals(
            listOf(AudioRange(1_000L, 2_500L), AudioRange(6_000L, 10_000L)),
            missing,
        )
    }

    @Test
    fun `missingRangesFor is empty when live transcription covered the whole recording`() {
        val snapshot = LiveTranscriptSnapshot(
            processedUntilMs = 10_000L,
            lastOfferedEndMs = 10_000L,
            complete = true,
        )

        assertTrue(snapshot.missingRangesFor(10_000L).isEmpty())
    }

    @Test
    fun `turnsForMissingRanges intersects gaps with diarization turns`() {
        val turns = listOf(
            DiarizationTurn(0L, 5_000L, speakerId = 2),
            DiarizationTurn(5_000L, 9_000L, speakerId = 1),
        )
        val missing = listOf(
            AudioRange(3_000L, 6_000L),
            AudioRange(8_000L, 10_000L),
        )

        val result = TranscriptGapPlanner.turnsForMissingRanges(missing, turns, 10_000L)

        assertEquals(
            listOf(
                DiarizationTurn(3_000L, 5_000L, speakerId = 2),
                DiarizationTurn(5_000L, 6_000L, speakerId = 1),
                DiarizationTurn(8_000L, 9_000L, speakerId = 1),
            ),
            result,
        )
    }

    @Test
    fun `turnsForMissingRanges uses speaker one when diarization has no turns`() {
        val result = TranscriptGapPlanner.turnsForMissingRanges(
            listOf(AudioRange(1_000L, 3_000L), AudioRange(5_000L, 6_000L)),
            emptyList(),
            10_000L,
        )

        assertEquals(
            listOf(
                DiarizationTurn(1_000L, 3_000L, speakerId = 1),
                DiarizationTurn(5_000L, 6_000L, speakerId = 1),
            ),
            result,
        )
    }

    @Test
    fun `turnsForMissingRanges ignores gaps outside diarization turns`() {
        val turns = listOf(DiarizationTurn(0L, 2_000L, speakerId = 1))

        val result = TranscriptGapPlanner.turnsForMissingRanges(
            listOf(AudioRange(3_000L, 5_000L)),
            turns,
            10_000L,
        )

        assertTrue(result.isEmpty())
    }
}
