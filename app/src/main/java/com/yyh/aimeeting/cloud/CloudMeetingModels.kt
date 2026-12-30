package com.yyh.aimeeting.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Lifecycle of a cloud (minimal mode) meeting. */
enum class CloudMeetingPhase {
    IDLE,
    CONNECTING,
    RECORDING,
    PAUSED,
    FINALIZING,
    COMPLETED,
    FAILED,
}

/** One transcript segment returned by the cloud service. */
data class CloudTranscriptSegment(
    val id: Long?,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val speakerId: Int? = null,
)

/** In-memory state observed by the minimal-mode UI. */
data class CloudMeetingState(
    val phase: CloudMeetingPhase = CloudMeetingPhase.IDLE,
    val meetingId: String? = null,
    val title: String? = null,
    val elapsedMs: Long = 0L,
    val statusText: String = "",
    val model: String? = null,
    val segments: List<CloudTranscriptSegment> = emptyList(),
    val partialText: String = "",
    val summary: String? = null,
    val summaryStatus: String? = null,
    val error: String? = null,
)

object CloudMeetingBus {
    private val _state = MutableStateFlow(CloudMeetingState())
    val state: StateFlow<CloudMeetingState> = _state.asStateFlow()

    val isActive: Boolean
        get() = _state.value.phase in setOf(
            CloudMeetingPhase.CONNECTING,
            CloudMeetingPhase.RECORDING,
            CloudMeetingPhase.PAUSED,
            CloudMeetingPhase.FINALIZING,
        )

    fun update(transform: (CloudMeetingState) -> CloudMeetingState) {
        _state.update(transform)
    }

    fun set(state: CloudMeetingState) {
        _state.value = state
    }

    fun clear() {
        _state.value = CloudMeetingState()
    }
}

/** Shared JSON parser for cloud HTTP/WebSocket payloads. */
val CloudJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

@Serializable
data class CloudCreateRequest(
    val title: String? = null,
    val language: String? = null,
)

@Serializable
data class CloudCreateResponse(
    val id: String,
    val title: String? = null,
    val created_at: String? = null,
    val websocket_path: String,
)

@Serializable
data class CloudSegmentDto(
    val id: Long? = null,
    val seq: Int? = null,
    val start_ms: Long = 0L,
    val end_ms: Long = 0L,
    val text: String = "",
    val speaker_id: Int? = null,
    val language: String? = null,
    val model: String? = null,
)

@Serializable
data class CloudWsEvent(
    val type: String,
    val stage: String? = null,
    val model: String? = null,
    val meeting_id: String? = null,
    val id: Long? = null,
    val seq: Int? = null,
    val start_ms: Long? = null,
    val end_ms: Long? = null,
    val text: String? = null,
    val speaker_id: Int? = null,
    val language: String? = null,
    val summary: String? = null,
    val summary_status: String? = null,
    val summary_model: String? = null,
    val duration_ms: Long? = null,
    val segments: List<CloudSegmentDto> = emptyList(),
    val message: String? = null,
    val status: String? = null,
)
