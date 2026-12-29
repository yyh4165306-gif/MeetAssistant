package com.yyh.aimeeting.meeting

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.yyh.aimeeting.asr.AsrTextNormalizer
import com.yyh.aimeeting.asr.SherpaOnlineAsrEngine
import com.yyh.aimeeting.debug.AppLog
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Transcribes meeting audio while it is being recorded and publishes live segments through
 * [LiveTranscriptState].
 *
 * Audio chunks come from [MeetingAudioRecorder] on its capture thread and are queued; one worker
 * coroutine owns the native recognizer and never runs on the main thread. Mandarin uses the
 * streaming transducer (partial text + endpoint detection); offline models accumulate short
 * utterances (energy-based silence split, max 12 s) and decode each utterance.
 *
 * [finish] returns quickly: it stops processing queued audio, flushes only the current utterance and
 * returns a [LiveTranscriptSnapshot] containing completed segments plus the ranges that were
 * dropped or left unprocessed. [MeetingProcessor] only re-transcribes those gaps instead of the
 * whole recording. [onSnapshot] is invoked while recording so the snapshot survives process death.
 */
class MeetingLiveTranscriber(
    private val modelKind: MeetingModelKind,
    private val modelDir: File,
    private val onState: (LiveTranscriptState) -> Unit = {},
    private val onSnapshot: (LiveTranscriptSnapshot) -> Unit = {},
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Channel<Command>(COMMAND_CAPACITY)
    private val lock = Any()
    private val segments = ArrayList<TranscriptSegment>()
    private val droppedRanges = ArrayList<AudioRange>()

    @Volatile
    private var snapshot: List<TranscriptSegment> = emptyList()

    @Volatile
    private var released = false

    @Volatile
    private var finishRequested = false

    @Volatile
    private var workerDone = false

    @Volatile
    private var finishDeferred: CompletableDeferred<LiveTranscriptSnapshot>? = null

    @Volatile
    private var fatalError: String? = null

    @Volatile
    private var processedUntilMs = 0L

    @Volatile
    private var lastOfferedEndMs = 0L

    @Volatile
    private var lastNotifiedProcessedMs = 0L

    private var paused = false
    private var status = "正在准备实时转写…"
    private var lastPartial = ""
    private var lastPartialPublishAt = 0L
    private val worker: Job = scope.launch { runWorker() }

    /** Called from the recorder capture thread; must not block. */
    fun offer(
        samples: ShortArray,
        startMs: Long,
        endMs: Long = startMs + samples.size * 1000L / SAMPLE_RATE,
    ) {
        if (released || finishRequested) return
        synchronized(lock) {
            val previousEnd = lastOfferedEndMs
            if (startMs > previousEnd + 1L) {
                // A chunk between previousEnd and startMs was never offered (callback failure or
                // lost audio); record it so the gap is transcribed after recording.
                addDroppedRangeLocked(previousEnd, startMs)
            }
            if (endMs > lastOfferedEndMs) lastOfferedEndMs = endMs
        }
        if (commands.trySend(Command.Audio(samples, startMs, endMs)).isFailure) {
            val firstDrop = synchronized(lock) {
                val wasEmpty = droppedRanges.isEmpty()
                addDroppedRangeLocked(startMs, endMs)
                wasEmpty
            }
            if (firstDrop) {
                AppLog.w(TAG, "实时转写队列已满，记录缺口 ${startMs}ms-${endMs}ms，停止后仅补转写缺口")
            }
        }
    }

    fun pause() {
        if (!released) commands.trySend(Command.Pause)
    }

    fun resume() {
        if (!released) commands.trySend(Command.Resume)
    }

    /**
     * Stops waiting for queued audio, flushes the current utterance and returns completed segments
     * plus missing ranges. Never returns null; on timeout the already completed segments are
     * returned so [MeetingProcessor] can finish the remaining tail.
     */
    suspend fun finish(): LiveTranscriptSnapshot {
        if (released || workerDone) return currentSnapshot(complete = false)
        val deferred = synchronized(lock) {
            finishDeferred ?: CompletableDeferred<LiveTranscriptSnapshot>().also {
                finishDeferred = it
            }
        }
        finishRequested = true
        // Wake the worker if it is blocked on an empty channel. If the channel is full the worker
        // will see finishRequested after its current command without needing this sentinel.
        commands.trySend(Command.Finish(deferred))
        return withTimeoutOrNull(FINISH_TIMEOUT_MS) { deferred.await() } ?: run {
            AppLog.w(
                TAG,
                "实时转写收尾超时，使用已完成 ${snapshot.size} 段，剩余音频交由会后补转写",
            )
            currentSnapshot(complete = false)
        }
    }

    /** Stops the worker and releases the native model. Safe to call repeatedly. */
    fun release() {
        if (released) return
        released = true
        commands.close()
        scope.cancel()
    }

    private suspend fun runWorker() {
        var engine: LiveEngine? = null
        try {
            publish(partial = "", force = true)
            engine = try {
                createEngine()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                recordFatalError(error)
                publish(partial = "", force = true)
                notifySnapshot()
                null
            }
            if (engine != null) {
                status = "实时转写中"
                publish(partial = "", force = true)
            }
            while (true) {
                val command = commands.receiveCatching().getOrNull() ?: break
                if (finishRequested) {
                    val active = engine
                    engine = null
                    finishNow(active)
                    return
                }
                when (command) {
                    is Command.Audio -> {
                        val active = engine ?: continue
                        if (paused) continue
                        val endMs = command.endMs
                        try {
                            val update = active.accept(toFloatArray(command.samples), command.startMs)
                            recordProcessed(endMs)
                            if (update.segment != null) {
                                addSegment(update.segment)
                                lastPartial = ""
                                publish(partial = "", force = true)
                                notifySnapshot()
                            } else if (update.partial.isNotEmpty() && update.partial != lastPartial) {
                                val now = System.nanoTime() / 1_000_000L
                                if (now - lastPartialPublishAt >= PARTIAL_PUBLISH_INTERVAL_MS) {
                                    lastPartial = update.partial
                                    lastPartialPublishAt = now
                                    publish(partial = update.partial)
                                }
                            }
                            maybeNotifyProgress(endMs)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            failEngine(active, error)
                            engine = null
                        }
                    }

                    Command.Pause -> {
                        engine?.let { flushEngine(it) }
                        paused = true
                        status = "实时转写已暂停"
                        publish(partial = "", force = true)
                        notifySnapshot()
                    }

                    Command.Resume -> {
                        paused = false
                        if (engine != null) status = "实时转写中"
                        publish(partial = "", force = true)
                    }

                    is Command.Finish -> {
                        val active = engine
                        engine = null
                        finishNow(active)
                        return
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            recordFatalError(error)
            publish(partial = "", force = true)
        } finally {
            workerDone = true
            runCatching { engine?.release() }
            val pending = synchronized(lock) { finishDeferred }
            if (pending != null && !pending.isCompleted) {
                pending.complete(currentSnapshot(complete = false))
            }
        }
    }

    private fun finishNow(engine: LiveEngine?) {
        if (engine != null) {
            flushEngine(engine)
            runCatching { engine.release() }
        }
        val complete = fatalError == null &&
            synchronized(lock) { droppedRanges.isEmpty() } &&
            processedUntilMs >= lastOfferedEndMs
        status = when {
            fatalError != null -> "实时转写不可用"
            !complete -> "实时转写已结束，剩余音频将补转写"
            else -> "实时转写已结束"
        }
        val result = currentSnapshot(complete = complete)
        publish(partial = "", force = true)
        notifySnapshot(result)
        val pending = synchronized(lock) { finishDeferred }
        pending?.complete(result)
        val missingMs = result.missingRanges.sumOf { it.durationMs }
        AppLog.i(
            TAG,
            "实时转写结束 segments=${result.segments.size} processed=${result.processedUntilMs}ms " +
                "offered=${result.lastOfferedEndMs}ms missingRanges=${result.missingRanges.size} " +
                "missing=${missingMs}ms complete=$complete",
        )
    }

    private fun flushEngine(engine: LiveEngine) {
        try {
            val segment = engine.flush()
            if (segment != null) addSegment(segment)
            lastPartial = ""
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            failEngine(engine, error)
        }
    }

    private fun failEngine(engine: LiveEngine, error: Throwable) {
        if (error is CancellationException) throw error
        recordFatalError(error)
        runCatching { engine.release() }
        publish(partial = "", force = true)
        notifySnapshot()
    }

    private fun recordFatalError(error: Throwable) {
        val message = error.message ?: error.javaClass.simpleName
        fatalError = message
        status = "实时转写不可用，停止后将补转写剩余音频"
        AppLog.e(TAG, "实时转写引擎失败: $message", error)
    }

    private fun addSegment(segment: TranscriptSegment) {
        if (segment.text.isBlank()) return
        val stored = segment.copy(
            id = "live_${segments.size}_${segment.startMs}",
            source = LiveTranscriptAligner.SOURCE_LIVE_ASR,
        )
        segments += stored
        snapshot = segments.toList()
    }

    private fun recordProcessed(endMs: Long) {
        if (endMs > processedUntilMs) processedUntilMs = endMs
    }

    private fun maybeNotifyProgress(endMs: Long) {
        if (endMs - lastNotifiedProcessedMs >= SNAPSHOT_INTERVAL_MS) {
            lastNotifiedProcessedMs = endMs
            notifySnapshot()
        }
    }

    private fun addDroppedRangeLocked(startMs: Long, endMs: Long) {
        if (endMs <= startMs) return
        val last = droppedRanges.lastOrNull()
        if (last != null && startMs <= last.endMs) {
            if (endMs > last.endMs) {
                droppedRanges[droppedRanges.lastIndex] = last.copy(endMs = endMs)
            }
        } else {
            droppedRanges += AudioRange(startMs, endMs)
        }
    }

    private fun currentSnapshot(complete: Boolean): LiveTranscriptSnapshot {
        val missing = synchronized(lock) { droppedRanges.toList() }
        return LiveTranscriptSnapshot(
            segments = snapshot,
            missingRanges = missing,
            processedUntilMs = processedUntilMs,
            lastOfferedEndMs = lastOfferedEndMs,
            complete = complete,
            error = fatalError,
        )
    }

    private fun notifySnapshot(result: LiveTranscriptSnapshot = currentSnapshot(complete = false)) {
        runCatching { onSnapshot(result) }
    }

    private fun publish(partial: String, force: Boolean = false) {
        val state = LiveTranscriptState(
            segments = snapshot,
            partialText = partial,
            status = status,
            error = fatalError,
        )
        runCatching { onState(state) }
    }

    private fun createEngine(): LiveEngine = when (modelKind) {
        MeetingModelKind.MANDARIN -> StreamingLiveEngine(modelDir)
        else -> OfflineLiveEngine(modelKind, modelDir, offlineThreads())
    }

    private fun offlineThreads(): Int =
        (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, MAX_OFFLINE_THREADS)

    private fun toFloatArray(samples: ShortArray): FloatArray =
        FloatArray(samples.size) { index -> samples[index] / 32768f }

    private sealed interface Command {
        class Audio(val samples: ShortArray, val startMs: Long, val endMs: Long) : Command
        data object Pause : Command
        data object Resume : Command
        class Finish(val deferred: CompletableDeferred<LiveTranscriptSnapshot>) : Command
    }

    private data class LiveUpdate(
        val segment: TranscriptSegment? = null,
        val partial: String = "",
    )

    private interface LiveEngine {
        fun accept(samples: FloatArray, startMs: Long): LiveUpdate
        fun flush(): TranscriptSegment?
        fun release()
    }

    /** Streaming Zipformer: partial text plus endpoint detection and a 15 s maximum segment. */
    private class StreamingLiveEngine(modelDir: File) : LiveEngine {
        private val engine = SherpaOnlineAsrEngine.load(modelDir, numThreads = NUM_THREADS)
        private var segmentStartMs: Long? = null
        private var segmentEndMs: Long = 0L
        private var released = false

        override fun accept(samples: FloatArray, startMs: Long): LiveUpdate {
            if (released || samples.isEmpty()) return LiveUpdate()
            val start = segmentStartMs ?: startMs.also { segmentStartMs = it }
            segmentEndMs = startMs + samples.size * 1000L / SAMPLE_RATE
            engine.accept(samples)
            engine.decode()
            val partial = AsrTextNormalizer.normalize(engine.partialText(), MAX_TEXT_LENGTH)
            if (engine.isEndpoint() || segmentEndMs - start >= MAX_STREAMING_SEGMENT_MS) {
                val text = AsrTextNormalizer.normalize(engine.finish(), MAX_TEXT_LENGTH)
                engine.reset()
                segmentStartMs = null
                val segment = if (text.isBlank()) {
                    null
                } else {
                    transcriptSegment(start, segmentEndMs, text)
                }
                return LiveUpdate(segment = segment, partial = "")
            }
            return LiveUpdate(partial = partial)
        }

        override fun flush(): TranscriptSegment? {
            if (released) return null
            val start = segmentStartMs ?: return null
            val end = segmentEndMs
            val text = AsrTextNormalizer.normalize(engine.finish(), MAX_TEXT_LENGTH)
            engine.reset()
            segmentStartMs = null
            return if (text.isBlank() || end <= start) null else transcriptSegment(start, end, text)
        }

        override fun release() {
            if (released) return
            released = true
            engine.release()
        }
    }

    /**
     * Offline Paraformer/Wenet/SenseVoice engine: accumulates audio and splits utterances on
     * ~0.8 s of quiet audio or 12 s maximum, then decodes the completed utterance.
     */
    private class OfflineLiveEngine(
        modelKind: MeetingModelKind,
        modelDir: File,
        numThreads: Int,
    ) : LiveEngine {
        private val recognizer = OfflineRecognizer(
            null,
            MeetingTranscriber().buildOfflineRecognizerConfig(
                modelKind,
                modelDir,
                numThreads = numThreads,
            ),
        )
        private val chunks = ArrayList<FloatArray>()
        private var pendingSamples = 0
        private var pendingStartMs = 0L
        private var pendingEndMs = 0L
        private var pendingPeak = 0f
        private var pendingSumSquares = 0.0
        private var silenceMs = 0L
        private var released = false

        override fun accept(samples: FloatArray, startMs: Long): LiveUpdate {
            if (released || samples.isEmpty()) return LiveUpdate()
            if (chunks.isEmpty()) pendingStartMs = startMs
            chunks += samples
            pendingSamples += samples.size
            pendingEndMs = startMs + samples.size * 1000L / SAMPLE_RATE
            var sumSquares = 0.0
            var peak = 0f
            for (sample in samples) {
                val absolute = abs(sample)
                if (absolute > peak) peak = absolute
                sumSquares += sample * sample
            }
            pendingPeak = max(pendingPeak, peak)
            pendingSumSquares += sumSquares
            val durationMs = samples.size * 1000L / SAMPLE_RATE
            val rms = sqrt(sumSquares / samples.size)
            if (rms < SILENCE_RMS) silenceMs += durationMs else silenceMs = 0L
            val totalMs = pendingSamples * 1000L / SAMPLE_RATE
            val shouldSplit = (silenceMs >= SILENCE_HOLD_MS && totalMs >= MIN_SEGMENT_MS) ||
                totalMs >= MAX_OFFLINE_SEGMENT_MS
            return if (shouldSplit) {
                LiveUpdate(segment = decodePending())
            } else {
                LiveUpdate()
            }
        }

        override fun flush(): TranscriptSegment? {
            if (released) return null
            return decodePending()
        }

        private fun decodePending(): TranscriptSegment? {
            if (pendingSamples <= 0) return null
            val start = pendingStartMs
            val end = pendingEndMs
            val peak = pendingPeak
            val rms = sqrt(pendingSumSquares / pendingSamples)
            val data = if (chunks.size == 1) {
                chunks[0]
            } else {
                FloatArray(pendingSamples).also { output ->
                    var offset = 0
                    for (chunk in chunks) {
                        chunk.copyInto(output, offset)
                        offset += chunk.size
                    }
                }
            }
            chunks.clear()
            pendingSamples = 0
            pendingEndMs = 0L
            pendingPeak = 0f
            pendingSumSquares = 0.0
            silenceMs = 0L
            if (peak < SILENCE_PEAK || rms < MIN_DECODE_RMS) return null
            val stream = recognizer.createStream()
            return try {
                stream.acceptWaveform(data, SAMPLE_RATE)
                recognizer.decode(stream)
                val raw = recognizer.getResult(stream).text
                if (AsrTextNormalizer.isNoSpeech(raw)) return null
                val text = AsrTextNormalizer.normalize(raw, MAX_TEXT_LENGTH)
                if (text.isBlank()) null else transcriptSegment(start, end, text)
            } finally {
                runCatching { stream.release() }
            }
        }

        override fun release() {
            if (released) return
            released = true
            recognizer.release()
        }
    }

    private companion object {
        const val TAG = "MeetingLive"
        const val SAMPLE_RATE = WavFileWriter.SAMPLE_RATE
        const val NUM_THREADS = 4
        const val MAX_OFFLINE_THREADS = 6
        const val MAX_TEXT_LENGTH = 4_000
        const val COMMAND_CAPACITY = 512
        const val FINISH_TIMEOUT_MS = 20_000L
        const val SNAPSHOT_INTERVAL_MS = 10_000L
        const val PARTIAL_PUBLISH_INTERVAL_MS = 300L
        const val MAX_STREAMING_SEGMENT_MS = 15_000L
        const val MAX_OFFLINE_SEGMENT_MS = 12_000L
        const val MIN_SEGMENT_MS = 1_000L
        const val SILENCE_HOLD_MS = 800L
        const val SILENCE_RMS = 0.002f
        const val MIN_DECODE_RMS = 0.0025f
        const val SILENCE_PEAK = 0.001f

        fun transcriptSegment(startMs: Long, endMs: Long, text: String): TranscriptSegment =
            TranscriptSegment(
                id = "",
                startMs = startMs.coerceAtLeast(0L),
                endMs = endMs.coerceAtLeast(startMs),
                text = text,
                speakerId = null,
                source = LiveTranscriptAligner.SOURCE_LIVE_ASR,
            )
    }
}
