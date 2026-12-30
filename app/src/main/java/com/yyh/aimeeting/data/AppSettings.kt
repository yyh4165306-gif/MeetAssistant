package com.yyh.aimeeting.data

/** Persisted meeting assistant configuration. */
data class AppSettings(
    /** "" = auto-detect; otherwise MeetingDeviceTier name (FLAGSHIP/MIDRANGE). */
    val meetingDeviceTier: String = "",
    /** OpenAI-compatible endpoint used for meeting minutes/summary analysis. */
    val meetingAiBaseUrl: String = DEFAULT_MEETING_AI_BASE_URL,
    val meetingAiApiKey: String = DEFAULT_MEETING_AI_API_KEY,
    val meetingAiModel: String = DEFAULT_MEETING_AI_MODEL,
    /** Minimal cloud mode: only a start-meeting button; audio is streamed to the cloud service. */
    val meetingMinimalMode: Boolean = false,
    val meetingCloudBaseUrl: String = DEFAULT_CLOUD_BASE_URL,
    val meetingCloudToken: String = DEFAULT_CLOUD_TOKEN,
) {
    companion object {
        /** Local LAN Magpie gateway; the phone reaches it through the host's LAN proxy. */
        const val DEFAULT_MEETING_AI_BASE_URL = "http://192.168.1.23:3425/v1"
        const val DEFAULT_MEETING_AI_API_KEY = "magpie"
        /** Magpie's DeepSeek routing group; can be changed from the model picker. */
        const val DEFAULT_MEETING_AI_MODEL = "auto/deepseek-v4.1-flash"

        /** Default cloud service address (Docker Compose maps the API/admin to host port 20000). */
        const val DEFAULT_CLOUD_BASE_URL = "http://192.168.1.23:20000"
        const val DEFAULT_CLOUD_TOKEN = ""
    }
}
