package com.yyh.aimeeting.cloudv2

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val V2Json: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

@Serializable
data class V2DeviceRegisterRequest(
    val device_id: String,
    val device_secret: String,
    val device_name: String? = null,
    val device_model: String? = null,
)

@Serializable
data class V2DeviceAccount(
    val account_id: String = "",
    val device_id: String = "",
    val verification_code: String = "",
    val device_name: String? = null,
    val device_model: String? = null,
)

@Serializable
data class V2ProfileResponse(
    val account: V2DeviceAccount = V2DeviceAccount(),
    val meeting_count: Int = 0,
    val cabinet_count: Int = 0,
)

@Serializable
data class V2CreateMeetingRequest(
    val title: String? = null,
    val language: String? = null,
)

@Serializable
data class V2CreateMeetingResponse(
    val id: String,
    val title: String? = null,
    val created_at: String? = null,
    val websocket_path: String,
)

@Serializable
data class V2Segment(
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
data class V2MeetingItem(
    val id: String = "",
    val title: String = "未命名会议",
    val status: String = "",
    val created_at: String? = null,
    val started_at: String? = null,
    val ended_at: String? = null,
    val duration_ms: Long = 0L,
    val language: String? = null,
    val asr_model: String? = null,
    val summary_status: String = "not_started",
    val summary_markdown: String? = null,
    val summary_preview: String? = null,
    val summary_model: String? = null,
    val audio_file: String? = null,
    val audio_bytes: Long = 0L,
    val cabinet_id: String? = null,
    val cabinet_name: String? = null,
    val visibility: String = "private",
    val oa_task_id: String? = null,
    val oa_synced_at: String? = null,
    val shared_at: String? = null,
    val owner_name: String? = null,
    val segment_count: Int = 0,
    val speaker_count: Int = 0,
    val error: String? = null,
    val segments: List<V2Segment> = emptyList(),
    val is_owner: Boolean = true,
    val match_type: String? = null,
    val snippet: String? = null,
    val score: Double? = null,
)

@Serializable
data class V2MeetingsResponse(
    val meetings: List<V2MeetingItem> = emptyList(),
    val count: Int = 0,
)

@Serializable
data class V2Cabinet(
    val id: String = "",
    val account_id: String = "",
    val name: String = "",
    val description: String = "",
    val created_at: String? = null,
    val updated_at: String? = null,
    val meeting_count: Int = 0,
)

@Serializable
data class V2CabinetsResponse(
    val cabinets: List<V2Cabinet> = emptyList(),
    val count: Int = 0,
)

@Serializable
data class V2CabinetRequest(
    val name: String,
    val description: String = "",
)

@Serializable
data class V2AssignCabinetRequest(
    val cabinet_id: String? = null,
)

@Serializable
data class V2SearchQuery(
    val terms: List<String> = emptyList(),
    val phrases: List<String> = emptyList(),
    val excludes: List<String> = emptyList(),
)

@Serializable
data class V2SearchResponse(
    val query: V2SearchQuery? = null,
    val results: List<V2MeetingItem> = emptyList(),
    val vector_enabled: Boolean = false,
)

@Serializable
data class V2AutoFileResponse(
    val ok: Boolean = false,
    val cabinet_id: String? = null,
    val cabinet_name: String? = null,
    val message: String? = null,
    val score: Double? = null,
)

@Serializable
data class V2AppUpdateInfo(
    val available: Boolean = false,
    val version_code: Int = 0,
    val version_name: String = "",
    val download_url: String = "",
    val size_bytes: Long = 0L,
    val sha256: String = "",
    val notes: String = "",
    val published_at: String? = null,
)

@Serializable
data class V2OaTaskResponse(
    val ok: Boolean = false,
    val task_id: String? = null,
    val synced_at: String? = null,
    val message: String? = null,
)
