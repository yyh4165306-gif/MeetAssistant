package com.yyh.aimeeting.cloudv2

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yyh.aimeeting.BuildConfig
import com.yyh.aimeeting.cloud.CloudMeetingBus
import com.yyh.aimeeting.cloud.CloudMeetingPhase
import com.yyh.aimeeting.cloud.CloudMeetingService
import com.yyh.aimeeting.cloud.CloudMeetingState
import com.yyh.aimeeting.ui.meeting.MarkdownPreview
import com.yyh.aimeeting.ui.meeting.formatMeetingDuration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private object IosColors {
    val Background = Color(0xFFF2F2F7)
    val Card = Color.White
    val SoftCard = Color(0xFFF8F8FA)
    val Text = Color(0xFF1C1C1E)
    val Secondary = Color(0xFF8E8E93)
    val Blue = Color(0xFF007AFF)
    val BlueSoft = Color(0xFFE8F2FF)
    val Green = Color(0xFF34C759)
    val GreenSoft = Color(0xFFE8F8ED)
    val Orange = Color(0xFFFF9F0A)
    val OrangeSoft = Color(0xFFFFF4E5)
    val Red = Color(0xFFFF3B30)
    val RedSoft = Color(0xFFFFECEA)
    val Separator = Color(0xFFE5E5EA)
    val Purple = Color(0xFF5856D6)
}

private val CloudLightColors = lightColorScheme(
    primary = IosColors.Blue,
    onPrimary = Color.White,
    background = IosColors.Background,
    onBackground = IosColors.Text,
    surface = IosColors.Card,
    onSurface = IosColors.Text,
    surfaceVariant = IosColors.Background,
    onSurfaceVariant = IosColors.Secondary,
    outline = IosColors.Separator,
)

private sealed interface CabinetDialogState {
    data object Create : CabinetDialogState
    data class Edit(val cabinet: V2Cabinet) : CabinetDialogState
}

@Composable
fun CloudV2Root(viewModel: CloudV2ViewModel = androidx.lifecycle.viewmodel.compose.viewModel()) {
    MaterialTheme(colorScheme = CloudLightColors) {
        CloudV2Content(viewModel)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudV2Content(viewModel: CloudV2ViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busState by CloudMeetingBus.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    var libraryOpen by rememberSaveable { mutableStateOf(false) }
    var recordingSession by rememberSaveable { mutableStateOf(false) }
    var cabinetDialog by remember { mutableStateOf<CabinetDialogState?>(null) }
    var pendingStart by remember { mutableStateOf(false) }
    var confirmDeleteCabinet by remember { mutableStateOf<V2Cabinet?>(null) }
    var confirmDeleteMeeting by remember { mutableStateOf<V2MeetingItem?>(null) }

    val activeBus = busState.phase == CloudMeetingPhase.CONNECTING ||
        busState.phase == CloudMeetingPhase.RECORDING ||
        busState.phase == CloudMeetingPhase.PAUSED ||
        busState.phase == CloudMeetingPhase.FINALIZING

    LaunchedEffect(activeBus) {
        if (activeBus) recordingSession = true
    }

    LaunchedEffect(state.message) {
        state.message?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.consumeMessage()
        }
    }
    LaunchedEffect(state.error) {
        state.error?.let { error ->
            snackbarHostState.showSnackbar("云端连接失败：$error")
        }
    }

    val permissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun launchRecording() {
        CloudMeetingBus.clear()
        recordingSession = true
        CloudMeetingService.start(context, BuildConfig.CLOUD_BASE_URL, "")
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (pendingStart && permissions.all { permission -> grants[permission] == true }) {
            pendingStart = false
            launchRecording()
        } else if (pendingStart) {
            pendingStart = false
            scope.launch { snackbarHostState.showSnackbar("需要录音和通知权限才能开始记录") }
        }
    }

    fun onStartRecording() {
        if (state.verificationCode.isBlank()) {
            viewModel.refreshAll()
            scope.launch { snackbarHostState.showSnackbar("正在连接云端，请稍后再试") }
            return
        }
        val missing = permissions.any { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
        if (missing) {
            pendingStart = true
            permissionLauncher.launch(permissions.toTypedArray())
        } else {
            launchRecording()
        }
    }

    fun openLibrary(view: CloudV2View, cabinetId: String? = null) {
        viewModel.selectView(view, cabinetId)
        libraryOpen = true
    }

    fun closeRecording() {
        recordingSession = false
        CloudMeetingBus.clear()
        viewModel.refreshAll()
    }

    val showRecording = recordingSession || activeBus
    val showDetail = !showRecording && (state.detail != null || state.detailLoading)

    BackHandler(enabled = showDetail) { viewModel.closeMeeting() }
    BackHandler(enabled = !showDetail && libraryOpen && !showRecording) { libraryOpen = false }

    Box(modifier = Modifier.fillMaxSize().background(IosColors.Background)) {
        when {
            showRecording -> CloudRecordingScreen(
                state = busState,
                onOpenDetail = { meetingId ->
                    recordingSession = false
                    CloudMeetingBus.clear()
                    viewModel.openMeeting(meetingId)
                    viewModel.refreshAll()
                },
                onFinished = {
                    recordingSession = false
                    CloudMeetingBus.clear()
                    viewModel.refreshAll()
                },
            )

            showDetail -> CloudMeetingDetailScreen(
                state = state,
                onBack = { viewModel.closeMeeting() },
                onToggleShare = viewModel::toggleShare,
                onOaTask = viewModel::generateOaTask,
                onAssignCabinet = viewModel::assignCabinet,
                onAutoFile = viewModel::autoFile,
                onDeleteMeeting = { meeting -> confirmDeleteMeeting = meeting },
                audioHeaders = mapOf(
                    "X-Device-Id" to CloudDeviceIdentity(context).deviceId,
                    "X-Device-Secret" to CloudDeviceIdentity(context).deviceSecret,
                ),
            )

            libraryOpen -> CloudLibraryScreen(
                state = state,
                onBack = { libraryOpen = false },
                onOpenMeeting = { meetingId -> viewModel.openMeeting(meetingId) },
                onSearch = { query -> viewModel.search(query, if (state.view == CloudV2View.CABINET) state.activeCabinetId else null) },
                onClearSearch = {
                    viewModel.selectView(
                        if (state.activeCabinetId != null) CloudV2View.CABINET else CloudV2View.ALL,
                        state.activeCabinetId,
                    )
                },
                onSelectView = { view -> viewModel.selectView(view) },
                onCreateCabinet = { cabinetDialog = CabinetDialogState.Create },
                onEditCabinet = { cabinet -> cabinetDialog = CabinetDialogState.Edit(cabinet) },
                onDeleteCabinet = { cabinet -> confirmDeleteCabinet = cabinet },
            )

            else -> ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = drawerState.isOpen,
                drawerContent = {
                    ModalDrawerSheet(
                        modifier = Modifier.width(330.dp).fillMaxHeight(),
                        drawerContainerColor = IosColors.Card,
                    ) {
                        CloudDrawerContent(
                            state = state,
                            onRefresh = { viewModel.refreshAll() },
                            onRefreshCode = viewModel::refreshCode,
                            onOpenAll = {
                                scope.launch { drawerState.close() }
                                openLibrary(CloudV2View.ALL)
                            },
                            onOpenPublic = {
                                scope.launch { drawerState.close() }
                                openLibrary(CloudV2View.PUBLIC)
                            },
                            onOpenCabinet = { cabinet ->
                                scope.launch { drawerState.close() }
                                openLibrary(CloudV2View.CABINET, cabinet.id)
                            },
                            onOpenMeeting = { meetingId ->
                                scope.launch { drawerState.close() }
                                libraryOpen = false
                                viewModel.openMeeting(meetingId)
                            },
                            onCreateCabinet = { cabinetDialog = CabinetDialogState.Create },
                            onCheckUpdate = { viewModel.checkForUpdate(autoPrompt = false) },
                            onUpdate = { viewModel.showUpdateDialog() },
                        )
                    }
                },
            ) {
                CloudHomeScreen(
                    verificationCode = state.verificationCode,
                    error = state.error,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onStart = ::onStartRecording,
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp),
        )
    }

    cabinetDialog?.let { dialog ->
        when (dialog) {
            CabinetDialogState.Create -> CabinetEditDialog(
                title = "新建文件柜",
                initialName = "",
                initialDescription = "",
                onDismiss = { cabinetDialog = null },
                onConfirm = { name, description ->
                    viewModel.createCabinet(name, description)
                    cabinetDialog = null
                },
            )

            is CabinetDialogState.Edit -> CabinetEditDialog(
                title = "编辑文件柜",
                initialName = dialog.cabinet.name,
                initialDescription = dialog.cabinet.description,
                onDismiss = { cabinetDialog = null },
                onConfirm = { name, description ->
                    viewModel.updateCabinet(dialog.cabinet.id, name, description)
                    cabinetDialog = null
                },
            )
        }
    }

    confirmDeleteCabinet?.let { cabinet ->
        AlertDialog(
            onDismissRequest = { confirmDeleteCabinet = null },
            title = { Text("删除文件柜？") },
            text = { Text("删除「${cabinet.name}」后，柜内会议会回到未归档状态，会议本身不会被删除。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteCabinet(cabinet.id)
                    confirmDeleteCabinet = null
                }) { Text("删除", color = IosColors.Red) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteCabinet = null }) { Text("取消") } },
        )
    }

    confirmDeleteMeeting?.let { meeting ->
        AlertDialog(
            onDismissRequest = { confirmDeleteMeeting = null },
            title = { Text("删除会议？") },
            text = { Text("录音、转写和纪要都会被删除，且无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteMeeting(meeting.id)
                    confirmDeleteMeeting = null
                }) { Text("删除", color = IosColors.Red) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteMeeting = null }) { Text("取消") } },
        )
    }

    val updateInfo = state.updateInfo
    if (state.updateDialogVisible && state.updateAvailable && updateInfo != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissUpdateDialog() },
            title = { Text("发现新版本 ${updateInfo.version_name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "当前版本 v${BuildConfig.VERSION_NAME}，新版本 ${updateInfo.version_name}" +
                            if (updateInfo.size_bytes > 0) "（${formatUpdateSize(updateInfo.size_bytes)}）" else "",
                        fontSize = 14.sp,
                        color = IosColors.Text,
                    )
                    if (updateInfo.notes.isNotBlank()) {
                        Text(updateInfo.notes, fontSize = 13.sp, color = IosColors.Secondary, lineHeight = 19.sp)
                    }
                    if (state.updateDownloading) {
                        LinearProgressIndicator(
                            progress = { state.updateProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(2.dp)),
                            color = IosColors.Blue,
                            trackColor = IosColors.Separator,
                        )
                        Text(
                            "正在下载 ${(state.updateProgress * 100).toInt().coerceIn(0, 100)}%",
                            fontSize = 12.sp,
                            color = IosColors.Secondary,
                        )
                    }
                    state.updateError?.let { error ->
                        Text("更新失败：$error", fontSize = 12.sp, color = IosColors.Red)
                    }
                    Text(
                        "Android 原生应用不支持安全热更新，将下载最新安装包并调起系统安装。",
                        fontSize = 11.sp,
                        color = IosColors.Secondary,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.downloadAndInstallUpdate() },
                    enabled = !state.updateDownloading,
                    colors = ButtonDefaults.buttonColors(containerColor = IosColors.Blue),
                ) { Text(if (state.updateDownloading) "下载中…" else "下载并安装") }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.dismissUpdateDialog() },
                    enabled = !state.updateDownloading,
                ) { Text("稍后") }
            },
        )
    }
}

@Composable
private fun CloudHomeScreen(
    verificationCode: String,
    error: String?,
    onOpenDrawer: () -> Unit,
    onStart: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(IosColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .padding(start = 16.dp, top = 8.dp)
                .size(44.dp)
                .clip(CircleShape)
                .background(IosColors.Card)
                .clickable(onClick = onOpenDrawer),
            contentAlignment = Alignment.Center,
        ) {
            Text("☰", fontSize = 21.sp, color = IosColors.Text)
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 36.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(220.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF3A99FF), Color(0xFF007AFF), Color(0xFF005DD6)),
                        ),
                    )
                    .clickable(onClick = onStart),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "开始记录",
                    color = Color.White,
                    fontSize = 27.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp,
                )
            }
            if (error != null) {
                Spacer(Modifier.height(22.dp))
                Text(
                    text = "无法连接云端，点击左上角菜单刷新重试",
                    color = IosColors.Secondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun CloudDrawerContent(
    state: CloudV2UiState,
    onRefresh: () -> Unit,
    onRefreshCode: () -> Unit,
    onOpenAll: () -> Unit,
    onOpenPublic: () -> Unit,
    onOpenCabinet: (V2Cabinet) -> Unit,
    onOpenMeeting: (String) -> Unit,
    onCreateCabinet: () -> Unit,
    onCheckUpdate: () -> Unit,
    onUpdate: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("会议助手", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = IosColors.Text)
            Spacer(Modifier.weight(1f))
            Text(
                text = "刷新",
                color = IosColors.Blue,
                fontSize = 14.sp,
                modifier = Modifier.clickable(onClick = onRefresh).padding(8.dp),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(IosColors.BlueSoft)
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设备验证码", fontSize = 13.sp, color = IosColors.Blue, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                Text(
                    text = "刷新",
                    fontSize = 12.sp,
                    color = IosColors.Blue,
                    modifier = Modifier.clickable(onClick = onRefreshCode).padding(4.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = state.verificationCode.ifBlank { "加载中…" },
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 6.sp,
                color = IosColors.Text,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "在管理面板输入此验证码即可查看会议记录",
                    fontSize = 11.sp,
                    color = IosColors.Secondary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "复制",
                    fontSize = 12.sp,
                    color = IosColors.Blue,
                    modifier = Modifier
                        .clickable {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("verification_code", state.verificationCode),
                            )
                        }
                        .padding(4.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(IosColors.SoftCard)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "管理面板",
                fontSize = 13.sp,
                color = IosColors.Secondary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "${BuildConfig.CLOUD_BASE_URL.trimEnd('/')}/admin/",
                fontSize = 14.sp,
                color = IosColors.Blue,
                fontWeight = FontWeight.Medium,
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                AppUpdateCard(
                    state = state,
                    onCheckUpdate = onCheckUpdate,
                    onUpdate = onUpdate,
                )
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("会议记录", fontSize = 13.sp, color = IosColors.Secondary, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "全部 ${state.meetings.size} · 公共 ${state.publicMeetings.size}",
                        fontSize = 12.sp,
                        color = IosColors.Secondary,
                    )
                }
            }
            item {
                DrawerNavRow(icon = "🗂", label = "全部会议", count = state.meetings.size, onClick = onOpenAll)
            }
            item {
                DrawerNavRow(icon = "🌐", label = "公共空间", count = state.publicMeetings.size, onClick = onOpenPublic)
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("文件柜", fontSize = 13.sp, color = IosColors.Secondary, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "＋ 新建",
                        fontSize = 13.sp,
                        color = IosColors.Blue,
                        modifier = Modifier.clickable(onClick = onCreateCabinet).padding(4.dp),
                    )
                }
            }
            if (state.cabinets.isEmpty()) {
                item {
                    Text(
                        "还没有文件柜，创建后可用于整理和 AI 自动归档会议",
                        fontSize = 12.sp,
                        color = IosColors.Secondary,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
            }
            items(state.cabinets, key = { "cabinet_${it.id}" }) { cabinet ->
                DrawerNavRow(
                    icon = "📁",
                    label = cabinet.name,
                    count = cabinet.meeting_count,
                    onClick = { onOpenCabinet(cabinet) },
                )
            }
            if (state.meetings.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("最近会议", fontSize = 13.sp, color = IosColors.Secondary, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                    }
                }
                items(state.meetings, key = { "recent_${it.id}" }) { meeting ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onOpenMeeting(meeting.id) }
                            .padding(vertical = 9.dp, horizontal = 8.dp),
                    ) {
                        Text(
                            text = meeting.title.ifBlank { "未命名会议" },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = IosColors.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${formatV2Time(meeting.created_at)} · ${formatMeetingDuration(meeting.duration_ms)}",
                            fontSize = 11.sp,
                            color = IosColors.Secondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppUpdateCard(
    state: CloudV2UiState,
    onCheckUpdate: () -> Unit,
    onUpdate: () -> Unit,
) {
    val info = state.updateInfo
    val statusText = when {
        state.updateDownloading -> "正在下载更新 ${(state.updateProgress * 100).toInt().coerceIn(0, 100)}%"
        state.updateAvailable && info != null -> buildString {
            append("发现新版本 ${info.version_name}")
            if (info.size_bytes > 0) append(" · ${formatUpdateSize(info.size_bytes)}")
        }
        state.updateChecking -> "正在检查更新…"
        state.updateError != null -> "更新失败：${state.updateError}"
        info != null && info.available -> "当前 v${BuildConfig.VERSION_NAME}，已是最新版本"
        else -> "当前 v${BuildConfig.VERSION_NAME}"
    }
    val actionText = when {
        state.updateDownloading || state.updateChecking -> ""
        state.updateAvailable -> "立即更新"
        else -> "检查更新"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(IosColors.SoftCard)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("应用更新", fontSize = 13.sp, color = IosColors.Secondary, fontWeight = FontWeight.Medium)
                Text(
                    text = statusText,
                    fontSize = 12.sp,
                    color = if (state.updateAvailable) IosColors.Blue else IosColors.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (actionText.isNotBlank()) {
                Text(
                    text = actionText,
                    fontSize = 13.sp,
                    color = IosColors.Blue,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable {
                            if (state.updateAvailable) onUpdate() else onCheckUpdate()
                        }
                        .padding(6.dp),
                )
            }
        }
        if (state.updateDownloading) {
            LinearProgressIndicator(
                progress = { state.updateProgress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                color = IosColors.Blue,
                trackColor = IosColors.Separator,
            )
        }
    }
}

private fun formatUpdateSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb) else "${bytes / 1024} KB"
}

@Composable
private fun DrawerNavRow(icon: String, label: String, count: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(icon, fontSize = 16.sp)
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            fontSize = 15.sp,
            color = IosColors.Text,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(count.toString(), fontSize = 12.sp, color = IosColors.Secondary)
    }
}

@Composable
private fun CloudLibraryScreen(
    state: CloudV2UiState,
    onBack: () -> Unit,
    onOpenMeeting: (String) -> Unit,
    onSearch: (String) -> Unit,
    onClearSearch: () -> Unit,
    onSelectView: (CloudV2View) -> Unit,
    onCreateCabinet: () -> Unit,
    onEditCabinet: (V2Cabinet) -> Unit,
    onDeleteCabinet: (V2Cabinet) -> Unit,
) {
    val cabinet = state.cabinets.firstOrNull { it.id == state.activeCabinetId }
    var query by rememberSaveable(state.view, state.activeCabinetId) { mutableStateOf(state.searchQuery) }
    val title = when (state.view) {
        CloudV2View.ALL -> "全部会议"
        CloudV2View.PUBLIC -> "公共空间"
        CloudV2View.CABINET -> cabinet?.name ?: "文件柜"
        CloudV2View.SEARCH -> "搜索会议"
    }
    val items = when {
        state.searchQuery.isNotBlank() -> state.searchResults.orEmpty()
        state.view == CloudV2View.ALL -> state.meetings
        state.view == CloudV2View.PUBLIC -> state.publicMeetings
        state.view == CloudV2View.CABINET -> state.meetings.filter { it.cabinet_id == state.activeCabinetId }
        else -> emptyList()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IosColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "← 返回",
                fontSize = 15.sp,
                color = IosColors.Blue,
                modifier = Modifier.clickable(onClick = onBack).padding(8.dp),
            )
            Text(
                text = title,
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = IosColors.Text,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.view == CloudV2View.CABINET && cabinet != null) {
                Text(
                    text = "编辑",
                    fontSize = 14.sp,
                    color = IosColors.Blue,
                    modifier = Modifier.clickable { onEditCabinet(cabinet) }.padding(8.dp),
                )
                Text(
                    text = "删除",
                    fontSize = 14.sp,
                    color = IosColors.Red,
                    modifier = Modifier.clickable { onDeleteCabinet(cabinet) }.padding(8.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = {
                    Text(
                        "搜索：关键词 空格多词 -排除 \"强匹配\"",
                        fontSize = 13.sp,
                        color = IosColors.Secondary,
                    )
                },
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
                trailingIcon = {
                    if (query.isNotBlank()) {
                        Text(
                            "✕",
                            fontSize = 14.sp,
                            color = IosColors.Secondary,
                            modifier = Modifier.clickable {
                                query = ""
                                onClearSearch()
                            }.padding(8.dp),
                        )
                    }
                },
            )
            Button(
                onClick = { onSearch(query) },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = IosColors.Blue),
                modifier = Modifier.height(52.dp),
            ) { Text("搜索") }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IosChip(label = "全部", selected = state.view == CloudV2View.ALL) { onSelectView(CloudV2View.ALL) }
            IosChip(label = "公共空间", selected = state.view == CloudV2View.PUBLIC) {
                onSelectView(CloudV2View.PUBLIC)
            }
            if (state.cabinets.isNotEmpty()) {
                Text(
                    "＋ 文件柜",
                    fontSize = 13.sp,
                    color = IosColors.Blue,
                    modifier = Modifier.clickable { onCreateCabinet() }.padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        if (state.searchQuery.isNotBlank() && state.searchMeta != null) {
            val meta = state.searchMeta
            val parts = buildList {
                if (meta.query?.terms?.isNotEmpty() == true) add("关键词：${meta.query.terms.joinToString(" + ")}")
                if (meta.query?.phrases?.isNotEmpty() == true) add("强匹配：${meta.query.phrases.joinToString(" ")}")
                if (meta.query?.excludes?.isNotEmpty() == true) add("排除：${meta.query.excludes.joinToString(" ")}")
                add(if (meta.vector_enabled) "语义检索已启用" else "语义检索未启用")
            }
            Text(
                parts.joinToString(" · "),
                fontSize = 11.sp,
                color = IosColors.Secondary,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
            )
        }

        if (state.busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }

        if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (state.searchQuery.isNotBlank()) "没有找到匹配的会议" else "暂无会议记录",
                    color = IosColors.Secondary,
                    fontSize = 15.sp,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items, key = { it.id }) { meeting ->
                    CloudMeetingCard(meeting = meeting, onClick = { onOpenMeeting(meeting.id) })
                }
            }
        }
    }
}

@Composable
private fun IosChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) IosColors.Blue else IosColors.Card)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = if (selected) Color.White else IosColors.Text,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun CloudMeetingCard(meeting: V2MeetingItem, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(IosColors.Card)
            .clickable(onClick = onClick)
            .padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = meeting.title.ifBlank { "未命名会议" },
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = IosColors.Text,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val matchLabel = when (meeting.match_type) {
                "keyword" -> "关键词"
                "semantic" -> "语义"
                else -> null
            }
            if (matchLabel != null) {
                CloudBadge(matchLabel, IosColors.Blue, IosColors.BlueSoft)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CloudBadge(statusLabel(meeting.status), IosColors.Text, IosColors.Background)
            if (meeting.summary_status == "ready") {
                CloudBadge("纪要已生成", IosColors.Green, IosColors.GreenSoft)
            }
            if (meeting.cabinet_name != null) {
                CloudBadge("📁 ${meeting.cabinet_name}", IosColors.Orange, IosColors.OrangeSoft)
            }
            if (meeting.visibility == "public") {
                CloudBadge("公共", IosColors.Blue, IosColors.BlueSoft)
            }
            if (meeting.oa_task_id != null) {
                CloudBadge("OA", IosColors.Green, IosColors.GreenSoft)
            }
        }
        val preview = meeting.snippet ?: meeting.summary_preview
        if (!preview.isNullOrBlank()) {
            Text(
                text = preview,
                fontSize = 13.sp,
                color = IosColors.Secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 18.sp,
            )
        }
        Text(
            text = "${formatV2Time(meeting.created_at)} · ${formatMeetingDuration(meeting.duration_ms)} · ${meeting.segment_count} 段",
            fontSize = 11.sp,
            color = IosColors.Secondary,
        )
    }
}

@Composable
private fun CloudBadge(text: String, color: Color, background: Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        color = color,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(background)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudMeetingDetailScreen(
    state: CloudV2UiState,
    onBack: () -> Unit,
    onToggleShare: () -> Unit,
    onOaTask: () -> Unit,
    onAssignCabinet: (String?) -> Unit,
    onAutoFile: () -> Unit,
    onDeleteMeeting: (V2MeetingItem) -> Unit,
    audioHeaders: Map<String, String>,
) {
    val meeting = state.detail
    if (meeting == null) {
        Box(Modifier.fillMaxSize().background(IosColors.Background), contentAlignment = Alignment.Center) {
            if (state.detailLoading) CircularProgressIndicator(color = IosColors.Blue) else Text("会议不存在", color = IosColors.Secondary)
        }
        return
    }
    var tab by rememberSaveable(meeting.id) { mutableStateOf("summary") }
    var showCabinetPicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IosColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "← 返回",
                fontSize = 15.sp,
                color = IosColors.Blue,
                modifier = Modifier.clickable(onClick = onBack).padding(8.dp),
            )
            Spacer(Modifier.weight(1f))
            if (meeting.is_owner) {
                Text(
                    text = "删除",
                    fontSize = 14.sp,
                    color = IosColors.Red,
                    modifier = Modifier.clickable { confirmDelete = true }.padding(8.dp),
                )
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 16.dp, end = 16.dp, bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(IosColors.Card)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = meeting.title.ifBlank { "未命名会议" },
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = IosColors.Text,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CloudBadge(statusLabel(meeting.status), IosColors.Text, IosColors.Background)
                        CloudBadge(
                            when (meeting.summary_status) {
                                "ready" -> "纪要已生成"
                                "empty_transcript" -> "无转写"
                                "failed" -> "纪要失败"
                                "not_configured" -> "未配置纪要模型"
                                else -> meeting.summary_status
                            },
                            if (meeting.summary_status == "ready") IosColors.Green else IosColors.Secondary,
                            if (meeting.summary_status == "ready") IosColors.GreenSoft else IosColors.Background,
                        )
                        if (meeting.visibility == "public") {
                            CloudBadge("已共享公共空间", IosColors.Blue, IosColors.BlueSoft)
                        }
                        val speakerCount = meeting.speaker_count.takeIf { it > 0 }
                            ?: meeting.segments.mapNotNull { it.speaker_id }.distinct().size
                        if (speakerCount > 0) {
                            CloudBadge("$speakerCount 位说话人", IosColors.Blue, IosColors.BlueSoft)
                        }
                        if (meeting.cabinet_name != null) {
                            CloudBadge("📁 ${meeting.cabinet_name}", IosColors.Orange, IosColors.OrangeSoft)
                        }
                        if (meeting.oa_task_id != null) {
                            CloudBadge("OA：${meeting.oa_task_id}", IosColors.Green, IosColors.GreenSoft)
                        }
                    }
                    Text(
                        text = "${formatV2Time(meeting.created_at)} · ${formatMeetingDuration(meeting.duration_ms)} · ${meeting.segment_count} 段转写",
                        fontSize = 12.sp,
                        color = IosColors.Secondary,
                    )
                    if (!meeting.is_owner && meeting.owner_name != null) {
                        Text("来源：${meeting.owner_name}", fontSize = 12.sp, color = IosColors.Secondary)
                    }
                }
            }

            item {
                IosSegmented(
                    options = listOf("audio" to "录音", "transcript" to "转写", "summary" to "纪要"),
                    selected = tab,
                    onSelect = { tab = it },
                )
            }

            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(IosColors.Card)
                        .padding(16.dp),
                ) {
                    when (tab) {
                        "audio" -> {
                            if (meeting.audio_file != null) {
                                CloudAudioPlayer(
                                    url = "${BuildConfig.CLOUD_BASE_URL.trimEnd('/')}/api/v1/me/meetings/${meeting.id}/audio",
                                    headers = audioHeaders,
                                )
                            } else {
                                Text("暂无录音文件", color = IosColors.Secondary, fontSize = 14.sp)
                            }
                        }

                        "transcript" -> {
                            val segments = meeting.segments
                            if (segments.isEmpty()) {
                                Text("暂无转写内容", color = IosColors.Secondary, fontSize = 14.sp)
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    segments.forEach { segment ->
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Text(
                                                text = formatMeetingDuration(segment.start_ms),
                                                fontSize = 11.sp,
                                                color = IosColors.Secondary,
                                                modifier = Modifier.width(42.dp).padding(top = 2.dp),
                                            )
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                if (segment.speaker_id != null) {
                                                    Text(
                                                        text = "说话人${segment.speaker_id}",
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = IosColors.Blue,
                                                    )
                                                }
                                                Text(
                                                    text = segment.text,
                                                    fontSize = 15.sp,
                                                    color = IosColors.Text,
                                                    lineHeight = 22.sp,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        else -> {
                            val summary = meeting.summary_markdown
                            if (!summary.isNullOrBlank()) {
                                MarkdownPreview(markdown = summary)
                            } else {
                                Text(
                                    text = when (meeting.summary_status) {
                                        "empty_transcript" -> "没有可总结的转写内容。"
                                        "not_configured" -> "尚未配置纪要模型。"
                                        "failed" -> "纪要生成失败：${meeting.error ?: "未知错误"}"
                                        "not_started" -> "纪要尚未生成。"
                                        else -> "暂无会议纪要。"
                                    },
                                    color = IosColors.Secondary,
                                    fontSize = 14.sp,
                                )
                            }
                        }
                    }
                }
            }

            if (meeting.is_owner) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(IosColors.Card)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("会议操作", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = IosColors.Text)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = onToggleShare,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (meeting.visibility == "public") IosColors.BlueSoft else IosColors.Blue,
                                    contentColor = if (meeting.visibility == "public") IosColors.Blue else Color.White,
                                ),
                            ) {
                                Text(if (meeting.visibility == "public") "取消共享" else "共享到公共空间", fontSize = 13.sp)
                            }
                            OutlinedButton(
                                onClick = onOaTask,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(if (meeting.oa_task_id != null) "重新生成 OA" else "生成 OA 待办", fontSize = 13.sp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { showCabinetPicker = true },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(meeting.cabinet_name?.let { "文件柜：$it" } ?: "移动到文件柜", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Button(
                                onClick = onAutoFile,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = IosColors.Purple),
                            ) {
                                Text("AI 自动归档", fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCabinetPicker) {
        AlertDialog(
            onDismissRequest = { showCabinetPicker = false },
            title = { Text("选择文件柜") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CabinetPickerRow("未归档", selected = meeting.cabinet_id == null) {
                        showCabinetPicker = false
                        onAssignCabinet(null)
                    }
                    state.cabinets.forEach { cabinet ->
                        CabinetPickerRow(cabinet.name, selected = meeting.cabinet_id == cabinet.id) {
                            showCabinetPicker = false
                            onAssignCabinet(cabinet.id)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showCabinetPicker = false }) { Text("关闭") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除会议？") },
            text = { Text("录音、转写和纪要都会被删除，且无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDeleteMeeting(meeting)
                }) { Text("删除", color = IosColors.Red) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun CabinetPickerRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("📁", fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 14.sp, color = IosColors.Text, modifier = Modifier.weight(1f))
        if (selected) Text("✓", color = IosColors.Blue, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun IosSegmented(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0xFFE9E9EF))
            .padding(3.dp),
    ) {
        options.forEach { (key, label) ->
            val active = key == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (active) Color.White else Color.Transparent)
                    .clickable { onSelect(key) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = IosColors.Text,
                )
            }
        }
    }
}

@Composable
private fun CloudAudioPlayer(url: String, headers: Map<String, String>) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableStateOf(0) }
    var position by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(url) {
        val mp = MediaPlayer()
        error = null
        prepared = false
        playing = false
        position = 0
        duration = 0
        try {
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            mp.setDataSource(context, Uri.parse(url), headers)
            mp.setOnPreparedListener { ready ->
                prepared = true
                duration = ready.duration.coerceAtLeast(0)
            }
            mp.setOnCompletionListener { finished ->
                playing = false
                position = 0
                runCatching { finished.seekTo(0) }
            }
            mp.setOnErrorListener { _, what, extra ->
                error = "音频加载失败（$what/$extra）"
                playing = false
                true
            }
            mp.prepareAsync()
        } catch (throwable: Throwable) {
            error = throwable.message ?: "音频加载失败"
        }
        player = mp
        onDispose {
            runCatching { mp.release() }
            player = null
        }
    }

    LaunchedEffect(playing) {
        while (playing) {
            val mp = player
            if (mp != null) {
                runCatching {
                    if (mp.isPlaying) {
                        position = mp.currentPosition
                        if (mp.duration > 0) duration = mp.duration
                    }
                }
            }
            delay(250)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(if (prepared) IosColors.Blue else IosColors.Separator)
                    .clickable(enabled = prepared) {
                        val mp = player ?: return@clickable
                        if (mp.isPlaying) {
                            runCatching { mp.pause() }
                            playing = false
                        } else {
                            runCatching { mp.start() }
                            playing = true
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (playing) "⏸" else "▶",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (!prepared && error == null) "音频加载中…" else if (playing) "正在播放" else "点击播放会议录音",
                    fontSize = 14.sp,
                    color = IosColors.Text,
                )
                Spacer(Modifier.height(4.dp))
                Slider(
                    value = position.toFloat().coerceIn(0f, duration.coerceAtLeast(1).toFloat()),
                    onValueChange = { value ->
                        position = value.toInt()
                        runCatching { player?.seekTo(position) }
                    },
                    valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                    enabled = prepared,
                )
                Row {
                    Text(formatMeetingDuration(position.toLong()), fontSize = 11.sp, color = IosColors.Secondary)
                    Spacer(Modifier.weight(1f))
                    Text(formatMeetingDuration(duration.toLong()), fontSize = 11.sp, color = IosColors.Secondary)
                }
            }
        }
        if (error != null) {
            Text(error ?: "", color = IosColors.Red, fontSize = 12.sp)
        }
    }
}

@Composable
private fun CloudRecordingScreen(
    state: CloudMeetingState,
    onOpenDetail: (String) -> Unit,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IosColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        when (state.phase) {
            CloudMeetingPhase.IDLE, CloudMeetingPhase.CONNECTING -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = IosColors.Blue)
                        Spacer(Modifier.height(14.dp))
                        Text("正在连接云端…", color = IosColors.Secondary, fontSize = 15.sp)
                        Spacer(Modifier.height(16.dp))
                        OutlinedButton(onClick = { CloudMeetingService.stop(context) }) { Text("取消") }
                    }
                }
            }

            CloudMeetingPhase.RECORDING, CloudMeetingPhase.PAUSED -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(IosColors.Card)
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (state.phase == CloudMeetingPhase.PAUSED) "已暂停" else "正在记录",
                        fontSize = 14.sp,
                        color = IosColors.Secondary,
                    )
                    Text(
                        text = formatMeetingDuration(state.elapsedMs),
                        fontSize = 52.sp,
                        fontWeight = FontWeight.Bold,
                        color = IosColors.Text,
                    )
                    Text(
                        text = state.statusText.ifBlank { "实时转写中" },
                        fontSize = 12.sp,
                        color = IosColors.Secondary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.phase == CloudMeetingPhase.RECORDING) {
                        OutlinedButton(
                            onClick = { CloudMeetingService.pause(context) },
                            modifier = Modifier.weight(1f).height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                        ) { Text("暂停") }
                    } else {
                        Button(
                            onClick = { CloudMeetingService.resume(context) },
                            modifier = Modifier.weight(1f).height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = IosColors.Blue),
                        ) { Text("继续") }
                    }
                    Button(
                        onClick = { CloudMeetingService.stop(context) },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = IosColors.Red),
                    ) { Text("结束记录") }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(IosColors.Card)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("实时转写", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = IosColors.Text)
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.segments.isEmpty() && state.partialText.isBlank()) {
                            Text("正在等待云端返回转写…", fontSize = 13.sp, color = IosColors.Secondary)
                        }
                        state.segments.takeLast(50).forEach { segment ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    formatMeetingDuration(segment.startMs),
                                    fontSize = 11.sp,
                                    color = IosColors.Secondary,
                                    modifier = Modifier.width(42.dp).padding(top = 2.dp),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    if (segment.speakerId != null) {
                                        Text(
                                            "说话人${segment.speakerId}",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = IosColors.Blue,
                                        )
                                    }
                                    Text(
                                        segment.text,
                                        fontSize = 15.sp,
                                        color = IosColors.Text,
                                        lineHeight = 22.sp,
                                    )
                                }
                            }
                        }
                        if (state.partialText.isNotBlank()) {
                            Text(state.partialText, fontSize = 15.sp, color = IosColors.Blue)
                        }
                    }
                }
            }

            CloudMeetingPhase.FINALIZING -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = IosColors.Blue)
                        Spacer(Modifier.height(14.dp))
                        Text("正在整理会议…", fontSize = 16.sp, color = IosColors.Text)
                        Spacer(Modifier.height(4.dp))
                        Text(state.statusText.ifBlank { "云端正在区分说话人与生成纪要，请稍候" }, fontSize = 12.sp, color = IosColors.Secondary)
                    }
                }
            }

            CloudMeetingPhase.COMPLETED -> {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(IosColors.Card).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("✓", fontSize = 40.sp, color = IosColors.Green, fontWeight = FontWeight.Bold)
                        Text("会议已保存到云端", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = IosColors.Text)
                        Text(
                            "${formatMeetingDuration(state.elapsedMs)} · ${state.segments.size} 段转写",
                            fontSize = 13.sp,
                            color = IosColors.Secondary,
                        )
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(IosColors.Card).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("会议纪要", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = IosColors.Text)
                        val summary = state.summary
                        if (!summary.isNullOrBlank()) {
                            MarkdownPreview(markdown = summary)
                        } else {
                            Text(
                                "暂无纪要（${state.summaryStatus ?: "empty"}）",
                                fontSize = 13.sp,
                                color = IosColors.Secondary,
                            )
                        }
                    }
                    if (!state.meetingId.isNullOrBlank()) {
                        Button(
                            onClick = { onOpenDetail(state.meetingId) },
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = IosColors.Blue),
                        ) { Text("查看会议详情") }
                    }
                    OutlinedButton(
                        onClick = onFinished,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("完成") }
                }
            }

            CloudMeetingPhase.FAILED -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("会议失败", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = IosColors.Text)
                        Text(state.error ?: "未知错误", fontSize = 14.sp, color = IosColors.Red, textAlign = TextAlign.Center)
                        Button(
                            onClick = onFinished,
                            modifier = Modifier.width(200.dp).height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = IosColors.Blue),
                        ) { Text("返回") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CabinetEditDialog(
    title: String,
    initialName: String,
    initialDescription: String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("说明（用于 AI 自动归档）") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onConfirm(name.trim(), description.trim()) },
                enabled = name.isNotBlank(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun statusLabel(status: String): String = when (status) {
    "completed" -> "已完成"
    "recording" -> "录音中"
    "finalizing" -> "整理中"
    "interrupted" -> "已中断"
    "failed" -> "失败"
    "created" -> "已创建"
    else -> status
}

private fun formatV2Time(value: String?): String {
    if (value.isNullOrBlank()) return "--"
    return runCatching {
        val zoned = java.time.OffsetDateTime.parse(value)
            .atZoneSameInstant(java.time.ZoneId.systemDefault())
        java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA).format(zoned)
    }.recoverCatching {
        val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val date: Date = parser.parse(value.take(19)) ?: Date()
        SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(date)
    }.getOrDefault(value)
}
