package com.yyh.aimeeting.meeting

import com.yyh.aimeeting.agent.ApiConfig
import com.yyh.aimeeting.agent.ChatMessage
import com.yyh.aimeeting.agent.OpenAiClient
import com.yyh.aimeeting.data.SettingsRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.first

/** Outcome of the LLM summary step. */
sealed interface SummaryResult {
    data class Ready(val markdown: String) : SummaryResult
    data class Failed(val message: String) : SummaryResult
    data object NotConfigured : SummaryResult
    data object EmptyTranscript : SummaryResult
}

/**
 * Generates the Markdown meeting minutes through the user's OpenAI-compatible endpoint.
 *
 * The system prompt is static so it can hit prefix caching. Only `content` is accepted: meetings
 * pass `allowReasoningFallback = false` so a model that spends its budget on `reasoning_content`
 * fails cleanly instead of persisting hidden reasoning as the summary.
 */
class MeetingSummaryService(
    private val settingsRepository: SettingsRepository,
    private val repository: MeetingRepository,
    private val openAiClient: OpenAiClient = OpenAiClient(),
) {

    suspend fun summarize(
        meta: MeetingMeta,
        segments: List<TranscriptSegment>,
        speakers: List<SpeakerInfo>,
    ): SummaryResult {
        if (segments.none { it.text.isNotBlank() }) return SummaryResult.EmptyTranscript

        val settings = settingsRepository.settings.first()
        if (settings.meetingAiBaseUrl.isBlank() ||
            settings.meetingAiApiKey.isBlank() ||
            settings.meetingAiModel.isBlank()
        ) {
            return SummaryResult.NotConfigured
        }
        val config = ApiConfig(
            baseUrl = settings.meetingAiBaseUrl,
            apiKey = settings.meetingAiApiKey,
            model = settings.meetingAiModel,
        )

        val messages = listOf(
            ChatMessage(role = "system", content = SYSTEM_PROMPT),
            ChatMessage(
                role = "user",
                content = buildUserPrompt(meta, segments, speakers),
            ),
        )
        val completion = openAiClient
            .withReadTimeout(SUMMARY_READ_TIMEOUT_SECONDS)
            .complete(
                config = config,
                messages = messages,
                maxTokens = MAX_SUMMARY_TOKENS,
                thinking = false,
                allowReasoningFallback = false,
            )
        val raw = completion.getOrElse { error ->
            return SummaryResult.Failed(error.message ?: "生成会议纪要失败")
        }
        val markdown = stripMarkdownFence(raw)
        if (markdown.isBlank()) {
            return SummaryResult.Failed("模型未返回纪要正文（可能只返回了思考内容）")
        }
        if (!repository.saveSummary(meta.id, markdown)) {
            return SummaryResult.Failed("无法保存会议纪要")
        }
        return SummaryResult.Ready(markdown)
    }

    /** Builds the user prompt with a speaker-labelled, timestamped transcript. */
    internal fun buildUserPrompt(
        meta: MeetingMeta,
        segments: List<TranscriptSegment>,
        speakers: List<SpeakerInfo>,
    ): String = buildUserPromptInternal(meta, segments, speakers)

    /**
     * Removes a leading/trailing Markdown code fence while preserving any other formatting.
     * Non-fence content is returned unchanged apart from trimming.
     */
    internal fun stripMarkdownFence(raw: String): String = stripMarkdownFenceInternal(raw)

    companion object {
        const val MAX_SUMMARY_TOKENS: Int = 2_048
        const val MAX_TRANSCRIPT_CHARS: Int = 16_000
        const val DEFAULT_SPEAKER_NAME: String = "说话人1"

        /** Long non-streaming completion; the agent's 45 s timeout is too short for minutes. */
        const val SUMMARY_READ_TIMEOUT_SECONDS: Long = 120L

        /** Static prefix: no timestamps or dynamic values, so it can be prefix-cached. */
        val SYSTEM_PROMPT: String = """
            你是一名专业的会议记录助手。会议转写来自离线 ASR，可能包含方言口音、同音错字和断句错误。
            请只输出 Markdown 格式的会议纪要正文，不要输出解释、前言或代码围栏。
            纪要必须包含以下章节：
            # 会议纪要
            ## 主题（根据内容概括具体主题，不要照抄默认标题）
            ## 时间
            ## 参会人（只列转写中明确出现的人名/称呼，不确定时标注“转写待核实”，没有则写“待确认”）
            ## 核心结论（只写已明确的结论/决定）
            ## 讨论要点（按主题分组，合并重复，区分已确认与讨论中/建议）
            ## 待办事项（Markdown 表格：事项｜负责人｜截止时间；只列明确提出的行动，不要把每个讨论点都写成待办；没有明确待办时写明）
            ## 风险与待确认（ASR 不清、数字冲突、未决事项；没有可省略）

            要求：
            - 只依据转写内容，严禁编造事实、人名、数字、金额、日期或承诺；无法确认写“待确认”。
            - 数字、金额、日期保留原意及年度/周期/范围上下文，禁止自行换算、求和或推断；出现冲突数字时并列保留并标注“数字冲突，待核实”。
            - 区分“已确认结论”与“建议/假设/个例”。
            - 使用转写中的说话人名称标注观点归属，例如“说话人1”。
            - 关键结论、数字和待办尽量附转写时间戳（如 [05:42]）。
        """.trimIndent()

        internal fun buildUserPromptInternal(
            meta: MeetingMeta,
            segments: List<TranscriptSegment>,
            speakers: List<SpeakerInfo>,
        ): String {
            val names = speakers.associate { it.id to it.displayName }
            val transcript = buildString {
                for (segment in segments) {
                    if (segment.text.isBlank()) continue
                    val speakerName = segment.speakerId
                        ?.let { id -> names[id] ?: "说话人$id" }
                        ?: DEFAULT_SPEAKER_NAME
                    append(speakerName)
                    append(" [")
                    append(formatTimestamp(segment.startMs))
                    append("] ")
                    append(segment.text.trim())
                    append('\n')
                }
            }.trimEnd()

            val limited = if (transcript.length > MAX_TRANSCRIPT_CHARS) {
                transcript.take(MAX_TRANSCRIPT_CHARS).trimEnd() +
                    "\n\n（转写内容过长，已截断，以上为前 $MAX_TRANSCRIPT_CHARS 字符）"
            } else {
                transcript
            }

            return buildString {
                append("会议标题：").append(meta.title).append('\n')
                append("会议时间：")
                    .append(formatDateTime(meta.startedAt ?: meta.createdAt))
                    .append('\n')
                append("会议方言：").append(meta.dialect.displayName).append('\n')
                append('\n')
                append("请根据以下按说话人标注的转写生成会议纪要：\n\n")
                append(limited)
            }
        }

        internal fun stripMarkdownFenceInternal(raw: String): String {
            var text = raw.trim()
            if (!text.startsWith("```")) return text
            val firstNewline = text.indexOf('\n')
            if (firstNewline < 0) return text
            val language = text.substring(3, firstNewline).trim().lowercase(Locale.ROOT)
            if (language.isNotEmpty() && language != "markdown" && language != "md") return text
            text = text.substring(firstNewline + 1).trimEnd()
            if (text.endsWith("```")) {
                text = text.removeSuffix("```").trimEnd()
            }
            return text.trim()
        }

        private fun formatTimestamp(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }

        private fun formatDateTime(timestamp: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(timestamp))
    }
}
