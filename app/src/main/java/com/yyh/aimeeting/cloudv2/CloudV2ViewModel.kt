package com.yyh.aimeeting.cloudv2

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yyh.aimeeting.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CloudV2View { ALL, PUBLIC, CABINET, SEARCH }

data class CloudV2UiState(
    val loading: Boolean = true,
    val account: V2DeviceAccount? = null,
    val verificationCode: String = "",
    val meetings: List<V2MeetingItem> = emptyList(),
    val publicMeetings: List<V2MeetingItem> = emptyList(),
    val cabinets: List<V2Cabinet> = emptyList(),
    val view: CloudV2View = CloudV2View.ALL,
    val activeCabinetId: String? = null,
    val searchQuery: String = "",
    val searchResults: List<V2MeetingItem>? = null,
    val searchMeta: V2SearchResponse? = null,
    val detail: V2MeetingItem? = null,
    val detailLoading: Boolean = false,
    val busy: Boolean = false,
    val updateInfo: V2AppUpdateInfo? = null,
    val updateAvailable: Boolean = false,
    val updateChecking: Boolean = false,
    val updateDownloading: Boolean = false,
    val updateProgress: Float = 0f,
    val updateError: String? = null,
    val updateDialogVisible: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

class CloudV2ViewModel(application: Application) : AndroidViewModel(application) {

    private val identity = CloudDeviceIdentity(application)
    private val api = CloudV2Api(identity)
    private val updateManager = AppUpdateManager(application)

    private val _state = MutableStateFlow(
        CloudV2UiState(verificationCode = identity.verificationCode),
    )
    val state: StateFlow<CloudV2UiState> = _state.asStateFlow()

    init {
        refreshAll(showLoading = true)
        checkForUpdate(autoPrompt = true)
    }

    fun refreshAll(showLoading: Boolean = false) {
        if (showLoading) _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            try {
                val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { "Android 设备" }
                val account = api.registerDevice(deviceName, Build.MODEL)
                val profile = api.profile()
                val meetings = api.listMeetings()
                val publicMeetings = api.listPublicMeetings()
                val cabinets = api.listCabinets()
                val code = profile.account.verification_code.ifBlank { account.verification_code }
                _state.update {
                    it.copy(
                        loading = false,
                        account = profile.account.takeIf { accountItem -> accountItem.account_id.isNotBlank() }
                            ?: account,
                        verificationCode = code,
                        meetings = meetings,
                        publicMeetings = publicMeetings,
                        cabinets = cabinets,
                        error = null,
                        detail = it.detail?.let { current ->
                            meetings.firstOrNull { meeting -> meeting.id == current.id } ?: current
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        loading = false,
                        error = error.message ?: "无法连接云端服务",
                    )
                }
            }
        }
    }

    fun refreshCode() {
        viewModelScope.launch {
            try {
                val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { "Android 设备" }
                val account = api.registerDevice(deviceName, Build.MODEL)
                _state.update {
                    it.copy(
                        verificationCode = account.verification_code,
                        message = "验证码已刷新",
                        error = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "刷新验证码失败") }
            }
        }
    }

    fun selectView(view: CloudV2View, cabinetId: String? = null) {
        _state.update {
            it.copy(
                view = view,
                activeCabinetId = if (view == CloudV2View.CABINET) cabinetId else null,
                searchQuery = "",
                searchResults = null,
                searchMeta = null,
            )
        }
    }

    fun search(query: String, cabinetId: String? = null) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            selectView(if (cabinetId != null) CloudV2View.CABINET else CloudV2View.ALL, cabinetId)
            return
        }
        _state.update {
            it.copy(
                view = if (cabinetId != null) CloudV2View.CABINET else CloudV2View.SEARCH,
                activeCabinetId = cabinetId,
                searchQuery = trimmed,
                busy = true,
            )
        }
        viewModelScope.launch {
            try {
                val response = api.search(trimmed, cabinetId)
                _state.update {
                    it.copy(
                        busy = false,
                        searchResults = response.results,
                        searchMeta = response,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(busy = false, message = error.message ?: "搜索失败") }
            }
        }
    }

    fun openMeeting(meetingId: String) {
        _state.update { it.copy(detailLoading = true) }
        viewModelScope.launch {
            try {
                val detail = api.getMeeting(meetingId)
                _state.update { it.copy(detailLoading = false, detail = detail) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update {
                    it.copy(detailLoading = false, message = error.message ?: "加载会议失败")
                }
            }
        }
    }

    fun closeMeeting() {
        _state.update { it.copy(detail = null, detailLoading = false) }
    }

    fun toggleShare() {
        val detail = _state.value.detail ?: return
        if (!detail.is_owner) return
        viewModelScope.launch {
            try {
                val makePublic = detail.visibility != "public"
                api.shareMeeting(detail.id, makePublic)
                val updated = api.getMeeting(detail.id)
                _state.update {
                    it.copy(
                        detail = updated,
                        message = if (makePublic) "已共享到公共空间" else "已取消公共共享",
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "共享操作失败") }
            }
        }
    }

    fun generateOaTask() {
        val detail = _state.value.detail ?: return
        if (!detail.is_owner) return
        viewModelScope.launch {
            try {
                val result = api.generateOaTask(detail.id)
                val updated = api.getMeeting(detail.id)
                _state.update {
                    it.copy(
                        detail = updated,
                        message = "${result.message ?: "已生成 OA 待办"}：${result.task_id.orEmpty()}",
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "生成 OA 待办失败") }
            }
        }
    }

    fun assignCabinet(cabinetId: String?) {
        val detail = _state.value.detail ?: return
        if (!detail.is_owner) return
        viewModelScope.launch {
            try {
                val updated = api.assignCabinet(detail.id, cabinetId)
                _state.update {
                    it.copy(
                        detail = updated,
                        message = if (cabinetId == null) "已移出文件柜" else "已移动到文件柜",
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "移动文件柜失败") }
            }
        }
    }

    fun autoFile() {
        val detail = _state.value.detail ?: return
        if (!detail.is_owner) return
        viewModelScope.launch {
            try {
                val result = api.autoFile(detail.id)
                val updated = api.getMeeting(detail.id)
                _state.update {
                    it.copy(
                        detail = updated,
                        message = result.message ?: if (result.ok) "AI 已自动归档" else "未找到合适的文件柜",
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "AI 自动归档失败") }
            }
        }
    }

    fun createCabinet(name: String, description: String) {
        viewModelScope.launch {
            try {
                api.createCabinet(name.trim(), description.trim())
                _state.update { it.copy(message = "文件柜已创建") }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "创建文件柜失败") }
            }
        }
    }

    fun updateCabinet(cabinetId: String, name: String, description: String) {
        viewModelScope.launch {
            try {
                api.updateCabinet(cabinetId, name.trim(), description.trim())
                _state.update { it.copy(message = "文件柜已更新") }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "更新文件柜失败") }
            }
        }
    }

    fun deleteCabinet(cabinetId: String) {
        viewModelScope.launch {
            try {
                api.deleteCabinet(cabinetId)
                _state.update { update ->
                    update.copy(
                        message = "文件柜已删除",
                        cabinets = update.cabinets.filterNot { cabinet -> cabinet.id == cabinetId },
                        activeCabinetId = if (update.activeCabinetId == cabinetId) null else update.activeCabinetId,
                        view = if (update.view == CloudV2View.CABINET && update.activeCabinetId == cabinetId) {
                            CloudV2View.ALL
                        } else {
                            update.view
                        },
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "删除文件柜失败") }
            }
        }
    }

    fun deleteMeeting(meetingId: String) {
        viewModelScope.launch {
            try {
                api.deleteMeeting(meetingId)
                _state.update {
                    it.copy(
                        detail = if (it.detail?.id == meetingId) null else it.detail,
                        message = "会议已删除",
                    )
                }
                refreshListsOnly()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(message = error.message ?: "删除会议失败") }
            }
        }
    }

    private suspend fun refreshListsOnly() {
        runCatching {
            val meetings = api.listMeetings()
            val publicMeetings = api.listPublicMeetings()
            val cabinets = api.listCabinets()
            _state.update {
                it.copy(meetings = meetings, publicMeetings = publicMeetings, cabinets = cabinets, error = null)
            }
            val detail = _state.value.detail
            val currentQuery = _state.value.searchQuery
            if (detail != null) {
                _state.update { it.copy(detail = api.getMeeting(detail.id)) }
            }
            if (currentQuery.isNotBlank()) {
                val response = api.search(currentQuery, _state.value.activeCabinetId)
                _state.update { it.copy(searchResults = response.results, searchMeta = response) }
            }
        }.onFailure { error ->
            _state.update { it.copy(message = error.message ?: "刷新会议列表失败") }
        }
    }

    fun checkForUpdate(autoPrompt: Boolean = false) {
        if (_state.value.updateChecking || _state.value.updateDownloading) return
        _state.update { it.copy(updateChecking = true, updateError = null) }
        viewModelScope.launch {
            try {
                val info = api.checkAppUpdate()
                val available = info.available &&
                    info.version_code > BuildConfig.VERSION_CODE &&
                    info.download_url.isNotBlank()
                _state.update { current ->
                    val message = when {
                        autoPrompt -> current.message
                        !info.available -> "更新服务暂无可用安装包"
                        !available -> "当前已是最新版本"
                        else -> current.message
                    }
                    current.copy(
                        updateChecking = false,
                        updateInfo = info,
                        updateAvailable = available,
                        updateError = null,
                        updateDialogVisible = current.updateDialogVisible || (autoPrompt && available),
                        message = message,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        updateChecking = false,
                        updateError = error.message ?: "检查更新失败",
                        message = if (!autoPrompt) (error.message ?: "检查更新失败") else it.message,
                    )
                }
            }
        }
    }

    fun showUpdateDialog() {
        if (_state.value.updateAvailable) {
            _state.update { it.copy(updateDialogVisible = true) }
        } else {
            checkForUpdate(autoPrompt = false)
        }
    }

    fun dismissUpdateDialog() {
        if (!_state.value.updateDownloading) {
            _state.update { it.copy(updateDialogVisible = false) }
        }
    }

    fun downloadAndInstallUpdate() {
        val current = _state.value
        val info = current.updateInfo ?: return
        if (!current.updateAvailable || current.updateDownloading) return
        if (!updateManager.hasInstallPermission()) {
            updateManager.openInstallPermissionSettings()
            _state.update {
                it.copy(
                    updateDialogVisible = false,
                    message = "请允许安装未知应用后再次点击更新",
                )
            }
            return
        }
        _state.update { it.copy(updateDownloading = true, updateProgress = 0f, updateError = null) }
        viewModelScope.launch {
            try {
                val file = updateManager.downloadApk(info) { progress ->
                    _state.update { it.copy(updateProgress = progress.coerceIn(0f, 1f)) }
                }
                _state.update { it.copy(updateDownloading = false, updateProgress = 1f) }
                val launched = updateManager.installApk(file)
                _state.update {
                    it.copy(
                        updateDialogVisible = false,
                        message = if (launched) "已打开系统安装程序" else "请允许安装未知应用后再次点击更新",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        updateDownloading = false,
                        updateError = error.message ?: "下载更新失败",
                        message = error.message ?: "下载更新失败",
                    )
                }
            }
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }
}
