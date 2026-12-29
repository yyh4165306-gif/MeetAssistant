package com.yyh.aimeeting.ui.meeting

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aimeeting.AiMeetingApp
import com.yyh.aimeeting.agent.ApiConfig
import com.yyh.aimeeting.agent.ConnectionTestResult
import com.yyh.aimeeting.agent.OpenAiClient
import com.yyh.aimeeting.asr.AsrModelPhase
import com.yyh.aimeeting.asr.AsrModelStatus
import com.yyh.aimeeting.data.AppSettings
import com.yyh.aimeeting.data.SettingsRepository
import com.yyh.aimeeting.debug.AppLog
import com.yyh.aimeeting.meeting.MeetingDeviceTier
import com.yyh.aimeeting.meeting.MeetingModelKind
import com.yyh.aimeeting.meeting.MeetingModelRegistry
import com.yyh.aimeeting.meeting.MeetingSessionBus
import com.yyh.aimeeting.meeting.MeetingStorageStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** True while an ASR model is downloading, verifying or extracting. */
fun AsrModelStatus.isBusyPhase(): Boolean =
    phase == AsrModelPhase.DOWNLOADING ||
        phase == AsrModelPhase.VERIFYING ||
        phase == AsrModelPhase.EXTRACTING

/** OpenAI-compatible endpoint/model used for meeting minutes analysis. */
data class MeetingAiConfig(
    val baseUrl: String = AppSettings.DEFAULT_MEETING_AI_BASE_URL,
    val apiKey: String = AppSettings.DEFAULT_MEETING_AI_API_KEY,
    val model: String = AppSettings.DEFAULT_MEETING_AI_MODEL,
)

/** Cloud minimal-mode configuration. */
data class CloudConfig(
    val minimalMode: Boolean = false,
    val baseUrl: String = AppSettings.DEFAULT_CLOUD_BASE_URL,
    val token: String = AppSettings.DEFAULT_CLOUD_TOKEN,
)

/**
 * State for the meeting home screen. All model downloads are explicit user actions; constructing
 * this view model only reads existing install metadata and the meeting list.
 */
class MeetingHomeViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AiMeetingApp
    private val settingsRepository = SettingsRepository(application)

    val session = MeetingSessionBus.state

    val meetings = app.meetingRepository.listMeetings()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /** Persisted manual choice, or the RAM-based recommendation when nothing is stored. */
    val deviceTier: StateFlow<MeetingDeviceTier> = settingsRepository.settings
        .map { settings ->
            parseTier(settings.meetingDeviceTier) ?: recommendedTier(application)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = recommendedTier(application),
        )

    val aiConfig: StateFlow<MeetingAiConfig> = settingsRepository.settings
        .map { settings ->
            MeetingAiConfig(
                baseUrl = settings.meetingAiBaseUrl,
                apiKey = settings.meetingAiApiKey,
                model = settings.meetingAiModel,
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = MeetingAiConfig(),
        )

    val cloudConfig: StateFlow<CloudConfig> = settingsRepository.settings
        .map { settings ->
            CloudConfig(
                minimalMode = settings.meetingMinimalMode,
                baseUrl = settings.meetingCloudBaseUrl,
                token = settings.meetingCloudToken,
            )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = CloudConfig(),
        )

    private val _cloudMessage = MutableStateFlow<String?>(null)
    val cloudMessage: StateFlow<String?> = _cloudMessage.asStateFlow()

    private val openAiClient = OpenAiClient(logger = { message -> AppLog.d(TAG_AI, message) })

    private val _availableModels = MutableStateFlow<List<String>>(emptyList())
    val availableModels: StateFlow<List<String>> = _availableModels.asStateFlow()

    private val _aiBusy = MutableStateFlow(false)
    val aiBusy: StateFlow<Boolean> = _aiBusy.asStateFlow()

    private val _aiMessage = MutableStateFlow<String?>(null)
    val aiMessage: StateFlow<String?> = _aiMessage.asStateFlow()

    val diarizationStatus = app.diarizationModelManager.status

    private val _storageStats = MutableStateFlow<MeetingStorageStats?>(null)
    val storageStats: StateFlow<MeetingStorageStats?> = _storageStats.asStateFlow()

    init {
        refreshModels()
        refreshStats()
    }

    fun modelStatus(kind: MeetingModelKind): StateFlow<AsrModelStatus> =
        app.meetingModelRegistry.status(kind)

    /** Cheap disk metadata refresh for every model plus the diarization model. */
    fun refreshModels() {
        viewModelScope.launch(Dispatchers.IO) {
            MeetingModelKind.values().forEach { kind ->
                runCatching { app.meetingModelRegistry.manager(kind).refresh() }
                    .onFailure {
                        AppLog.w(TAG, "刷新${kind.displayName}模型状态失败: ${it.message}")
                    }
            }
            runCatching { app.diarizationModelManager.refresh() }
                .onFailure { AppLog.w(TAG, "刷新说话人分离模型状态失败: ${it.message}") }
        }
    }

    fun refreshStats() {
        viewModelScope.launch {
            val stats = withContext(Dispatchers.IO) {
                runCatching { app.meetingRepository.stats() }.getOrNull()
            }
            _storageStats.value = stats
        }
    }

    fun selectDeviceTier(tier: MeetingDeviceTier) {
        viewModelScope.launch {
            runCatching { settingsRepository.setMeetingDeviceTier(tier.name) }
                .onFailure { AppLog.w(TAG, "保存会议设备档位失败: ${it.message}") }
        }
    }

    fun downloadModel(kind: MeetingModelKind) {
        if (modelStatus(kind).value.isBusyPhase()) return
        viewModelScope.launch {
            try {
                app.meetingModelRegistry.manager(kind).download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "下载${kind.displayName}模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelModelDownload(kind: MeetingModelKind) {
        app.meetingModelRegistry.manager(kind).cancel()
    }

    fun verifyModel(kind: MeetingModelKind) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.manager(kind).verify() }
                .onFailure { AppLog.e(TAG, "校验${kind.displayName}模型失败: ${it.message}", it) }
        }
    }

    fun deleteModel(kind: MeetingModelKind) {
        if (!MeetingModelRegistry.canDeleteModel(kind)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.meetingModelRegistry.deleteModel(kind) }
                .onFailure { AppLog.e(TAG, "删除${kind.displayName}模型失败: ${it.message}", it) }
            refreshStats()
        }
    }

    fun saveMeetingAiConfig(baseUrl: String, apiKey: String, model: String) {
        viewModelScope.launch {
            runCatching {
                settingsRepository.saveMeetingAiConfig(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    model = model.ifBlank { AppSettings.DEFAULT_MEETING_AI_MODEL },
                )
            }.onSuccess {
                _aiMessage.value = "会议 AI 配置已保存"
            }.onFailure {
                _aiMessage.value = "保存失败：${it.message ?: "未知错误"}"
            }
        }
    }

    fun loadMeetingModels(baseUrl: String, apiKey: String, model: String) {
        if (_aiBusy.value) return
        viewModelScope.launch {
            _aiBusy.value = true
            _aiMessage.value = null
            saveMeetingAiConfig(baseUrl, apiKey, model)
            val config = ApiConfig(
                baseUrl = baseUrl.trim(),
                apiKey = apiKey.trim(),
                model = model.trim().ifBlank { AppSettings.DEFAULT_MEETING_AI_MODEL },
            )
            val result = withContext(Dispatchers.IO) { openAiClient.listModels(config) }
            result.onSuccess { models ->
                _availableModels.value = models
                _aiMessage.value = "已加载 ${models.size} 个模型，可点击选择"
            }.onFailure { error ->
                _aiMessage.value = "加载模型列表失败：${error.message ?: "未知错误"}"
            }
            _aiBusy.value = false
        }
    }

    fun testMeetingAi(baseUrl: String, apiKey: String, model: String) {
        if (_aiBusy.value) return
        viewModelScope.launch {
            _aiBusy.value = true
            _aiMessage.value = null
            saveMeetingAiConfig(baseUrl, apiKey, model)
            val config = ApiConfig(
                baseUrl = baseUrl.trim(),
                apiKey = apiKey.trim(),
                model = model.trim().ifBlank { AppSettings.DEFAULT_MEETING_AI_MODEL },
            )
            val result = withContext(Dispatchers.IO) { openAiClient.testConnection(config) }
            _aiMessage.value = when (result) {
                is ConnectionTestResult.Success ->
                    "连接成功 · ${result.latencyMs}ms · ${result.model} · ${result.replyPreview}"

                is ConnectionTestResult.Failure -> "连接失败：${result.message}"
            }
            _aiBusy.value = false
        }
    }

    fun consumeAiMessage() {
        _aiMessage.value = null
    }

    fun setMinimalMode(enabled: Boolean) {
        viewModelScope.launch {
            runCatching { settingsRepository.setMeetingMinimalMode(enabled) }
                .onFailure { AppLog.w(TAG, "保存极简模式失败: ${it.message}") }
        }
    }

    fun saveCloudConfig(baseUrl: String, token: String) {
        viewModelScope.launch {
            val normalized = baseUrl.trim().trimEnd('/')
            runCatching {
                settingsRepository.saveMeetingCloudConfig(normalized, token)
            }.onSuccess {
                _cloudMessage.value = "云端配置已保存"
            }.onFailure {
                _cloudMessage.value = "保存失败：${it.message ?: "未知错误"}"
            }
        }
    }

    fun testCloudConnection(baseUrl: String) {
        viewModelScope.launch {
            val normalized = baseUrl.trim().trimEnd('/')
            if (normalized.isBlank()) {
                _cloudMessage.value = "请先填写云端服务地址"
                return@launch
            }
            _cloudMessage.value = "正在测试连接…"
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(8, TimeUnit.SECONDS)
                        .readTimeout(8, TimeUnit.SECONDS)
                        .build()
                    val request = Request.Builder().url("$normalized/health").get().build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            "连接失败：HTTP ${response.code}"
                        } else {
                            "连接成功：云端服务可用"
                        }
                    }
                }.getOrElse { error ->
                    "连接失败：${error.message ?: error.javaClass.simpleName}"
                }
            }
            _cloudMessage.value = result
        }
    }

    fun consumeCloudMessage() {
        _cloudMessage.value = null
    }

    fun downloadDiarization() {
        if (diarizationStatus.value.isBusy) return
        viewModelScope.launch {
            try {
                app.diarizationModelManager.download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e(TAG, "下载说话人分离模型失败: ${error.message}", error)
            }
        }
    }

    fun cancelDiarizationDownload() {
        app.diarizationModelManager.cancel()
    }

    fun verifyDiarization() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.diarizationModelManager.verify() }
                .onFailure { AppLog.e(TAG, "校验说话人分离模型失败: ${it.message}", it) }
        }
    }

    fun deleteDiarization() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { app.diarizationModelManager.delete() }
                .onFailure { AppLog.e(TAG, "删除说话人分离模型失败: ${it.message}", it) }
            refreshStats()
        }
    }

    private companion object {
        const val TAG = "MeetingHome"
        const val TAG_AI = "MeetingAI"

        fun parseTier(raw: String): MeetingDeviceTier? =
            MeetingDeviceTier.values().firstOrNull { it.name == raw }

        fun recommendedTier(context: Context): MeetingDeviceTier {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return MeetingDeviceTier.FLAGSHIP
            val memory = ActivityManager.MemoryInfo()
            runCatching { manager.getMemoryInfo(memory) }
            val totalGb = memory.totalMem / (1024L * 1024L * 1024L)
            return if (manager.isLowRamDevice || totalGb < 8L) {
                MeetingDeviceTier.MIDRANGE
            } else {
                MeetingDeviceTier.FLAGSHIP
            }
        }
    }
}
