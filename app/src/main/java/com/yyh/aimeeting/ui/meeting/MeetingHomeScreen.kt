package com.yyh.aimeeting.ui.meeting

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yyh.aimeeting.asr.AsrModelPhase
import com.yyh.aimeeting.asr.AsrModelStatus
import com.yyh.aimeeting.meeting.DiarizationModelPhase
import com.yyh.aimeeting.meeting.MeetingDeviceTier
import com.yyh.aimeeting.meeting.MeetingDialect
import com.yyh.aimeeting.meeting.MeetingDialectGroup
import com.yyh.aimeeting.meeting.MeetingForegroundService
import com.yyh.aimeeting.meeting.MeetingListEntry
import com.yyh.aimeeting.meeting.MeetingModelKind
import com.yyh.aimeeting.meeting.MeetingModelRegistry
import com.yyh.aimeeting.meeting.MeetingPhase
import com.yyh.aimeeting.meeting.MeetingSessionBus
import com.yyh.aimeeting.meeting.MeetingSessionState
import kotlinx.coroutines.launch

/**
 * Meeting entry screen: dialect/model setup, explicit downloads, start recording and recent
 * meetings. Nothing here downloads a model or starts a service without a tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeetingHomeScreen(
    snackbarHostState: SnackbarHostState,
    onOpenSession: (String?) -> Unit,
    onOpenDetail: (String) -> Unit,
    viewModel: MeetingHomeViewModel = viewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val cloudConfig by viewModel.cloudConfig.collectAsStateWithLifecycle()
    if (cloudConfig.minimalMode) {
        MinimalCloudScreen(
            config = cloudConfig,
            snackbarHostState = snackbarHostState,
            onExitMinimal = { viewModel.setMinimalMode(false) },
        )
        return
    }

    val session by viewModel.session.collectAsStateWithLifecycle()
    val meetings by viewModel.meetings.collectAsStateWithLifecycle()
    val diarization by viewModel.diarizationStatus.collectAsStateWithLifecycle()
    val storageStats by viewModel.storageStats.collectAsStateWithLifecycle()
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val aiBusy by viewModel.aiBusy.collectAsStateWithLifecycle()
    val aiMessage by viewModel.aiMessage.collectAsStateWithLifecycle()
    val cloudMessage by viewModel.cloudMessage.collectAsStateWithLifecycle()

    var aiBaseUrl by rememberSaveable { mutableStateOf("") }
    var aiApiKey by rememberSaveable { mutableStateOf("") }
    var aiModel by rememberSaveable { mutableStateOf("") }
    var aiFieldsEdited by rememberSaveable { mutableStateOf(false) }
    var cloudBaseUrl by rememberSaveable { mutableStateOf("") }
    var cloudToken by rememberSaveable { mutableStateOf("") }
    var cloudFieldsEdited by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(aiConfig) {
        if (!aiFieldsEdited) {
            aiBaseUrl = aiConfig.baseUrl
            aiApiKey = aiConfig.apiKey
            aiModel = aiConfig.model
        }
    }
    LaunchedEffect(cloudConfig) {
        if (!cloudFieldsEdited) {
            cloudBaseUrl = cloudConfig.baseUrl
            cloudToken = cloudConfig.token
        }
    }

    val deviceTier by viewModel.deviceTier.collectAsStateWithLifecycle()
    var dialectName by rememberSaveable { mutableStateOf(MeetingDialect.MANDARIN.name) }
    var sichuanUseFlagship by rememberSaveable { mutableStateOf(false) }
    val dialect = remember(dialectName) {
        runCatching { MeetingDialect.valueOf(dialectName) }
            .getOrDefault(MeetingDialect.MANDARIN)
    }
    val selectedModelKind = remember(dialect, deviceTier, sichuanUseFlagship) {
        if (dialect == MeetingDialect.SICHUAN && sichuanUseFlagship) {
            MeetingModelKind.FUNASR_NANO
        } else {
            MeetingModelRegistry.modelKindFor(dialect, deviceTier)
        }
    }
    val modelStatus: AsrModelStatus? = if (selectedModelKind != null) {
        val flow = remember(selectedModelKind) { viewModel.modelStatus(selectedModelKind) }
        val status by flow.collectAsStateWithLifecycle()
        status
    } else {
        null
    }

    LaunchedEffect(Unit) {
        viewModel.refreshModels()
        viewModel.refreshStats()
    }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val activeSession = session?.takeIf { MeetingSessionBus.isActivePhase(it.phase) }

    fun openActiveSession() {
        onOpenSession(activeSession?.meetingId?.takeIf { it.isNotBlank() })
    }

    fun showMessage(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    val startMeeting: () -> Unit = {
        val modelKind = selectedModelKind
        when {
            MeetingSessionBus.isActive -> openActiveSession()
            modelKind == null -> showMessage("「${dialect.displayName}」需要旗舰档 Fun-ASR-Nano 模型")
            modelStatus?.isReady != true -> showMessage("请先下载「${modelKind.shortName}」模型")
            else -> {
                runCatching { MeetingForegroundService.start(context, dialect, modelKind) }
                    .onSuccess { onOpenSession(null) }
                    .onFailure {
                        showMessage("无法开始会议：${it.message ?: "未知错误"}")
                    }
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (requiredPermissions.all { permission -> grants[permission] == true }) {
            startMeeting()
        } else {
            showMessage("需要录音和通知权限才能开始会议")
        }
    }

    val onStartClick: () -> Unit = {
        if (MeetingSessionBus.isActive) {
            openActiveSession()
        } else {
            val missing = requiredPermissions.any { permission ->
                ContextCompat.checkSelfPermission(context, permission) !=
                    PackageManager.PERMISSION_GRANTED
            }
            if (missing) {
                permissionLauncher.launch(requiredPermissions.toTypedArray())
            } else {
                startMeeting()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("会议助手") },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (activeSession != null) {
                ActiveSessionBanner(
                    session = activeSession,
                    onClick = { openActiveSession() },
                )
            }

            MeetingSectionCard(title = "设备档位") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MeetingDeviceTier.values().forEach { option ->
                        FilterChip(
                            selected = deviceTier == option,
                            onClick = {
                                viewModel.selectDeviceTier(option)
                                if (option == MeetingDeviceTier.MIDRANGE &&
                                    dialect.requiresFlagship
                                ) {
                                    dialectName = MeetingDialect.MANDARIN.name
                                }
                            },
                            label = { Text(option.displayName) },
                        )
                    }
                }
                Text(
                    text = deviceTier.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            MeetingSectionCard(title = "选择方言 / 口音") {
                DialectGroupRow(
                    group = MeetingDialectGroup.PRIMARY,
                    selected = dialect,
                    onSelect = { option ->
                        dialectName = option.name
                        if (option.requiresFlagship &&
                            deviceTier != MeetingDeviceTier.FLAGSHIP
                        ) {
                            viewModel.selectDeviceTier(MeetingDeviceTier.FLAGSHIP)
                        }
                    },
                )
                DialectGroupRow(
                    group = MeetingDialectGroup.FAMILY,
                    selected = dialect,
                    onSelect = { option ->
                        dialectName = option.name
                        if (option.requiresFlagship &&
                            deviceTier != MeetingDeviceTier.FLAGSHIP
                        ) {
                            viewModel.selectDeviceTier(MeetingDeviceTier.FLAGSHIP)
                        }
                    },
                )
                DialectGroupRow(
                    group = MeetingDialectGroup.REGION,
                    selected = dialect,
                    onSelect = { option ->
                        dialectName = option.name
                        if (option.requiresFlagship &&
                            deviceTier != MeetingDeviceTier.FLAGSHIP
                        ) {
                            viewModel.selectDeviceTier(MeetingDeviceTier.FLAGSHIP)
                        }
                    },
                )
                Text(
                    text = "模型只在点击下载后安装，不会自动联网下载。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (deviceTier == MeetingDeviceTier.FLAGSHIP) {
                    Text(
                        text = "旗舰档使用 Fun-ASR-Nano：支持吴语、粤语、闽语、客家话、赣语、湘语、" +
                            "晋语 7 大方言，并覆盖河南、陕西、湖北、四川、重庆、云南、贵州、" +
                            "广东、广西等 26 个地区口音。四川话默认使用更快的四川口音兼容模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "中端档使用轻量模型：仅提供普通话、粤语和四川口音兼容；" +
                            "选择其他方言会自动切换到旗舰档。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (dialect == MeetingDialect.SICHUAN) {
                    Text(
                        text = "四川话默认使用更快的中文 Paraformer 口音兼容模型（非专门的四川话声学模型）；" +
                            "也可以手动选择旗舰 Fun-ASR-Nano 对比。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = !sichuanUseFlagship,
                            onClick = { sichuanUseFlagship = false },
                            label = { Text("口音兼容 Paraformer（快）") },
                        )
                        FilterChip(
                            selected = sichuanUseFlagship,
                            onClick = { sichuanUseFlagship = true },
                            label = { Text("旗舰 Fun-ASR-Nano") },
                        )
                    }
                }
            }

            val modelKind = selectedModelKind
            if (modelKind == null) {
                MeetingSectionCard(title = "当前模型") {
                    Text(
                        text = "「${dialect.displayName}」需要旗舰档 Fun-ASR-Nano 全国方言模型。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = { viewModel.selectDeviceTier(MeetingDeviceTier.FLAGSHIP) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("切换到旗舰档")
                    }
                }
            } else {
                MeetingModelCard(
                    modelKind = modelKind,
                    status = modelStatus ?: AsrModelStatus(
                        phase = AsrModelPhase.NOT_DOWNLOADED,
                        modelId = modelKind.modelId,
                    ),
                    onDownload = { viewModel.downloadModel(modelKind) },
                    onCancel = { viewModel.cancelModelDownload(modelKind) },
                    onVerify = { viewModel.verifyModel(modelKind) },
                    onDelete = { viewModel.deleteModel(modelKind) },
                )
            }

            MeetingDiarizationCard(
                status = diarization,
                onDownload = viewModel::downloadDiarization,
                onCancel = viewModel::cancelDiarizationDownload,
                onVerify = viewModel::verifyDiarization,
                onDelete = viewModel::deleteDiarization,
            )

            MeetingSectionCard(title = "云端极简模式") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "开启极简模式",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "极简模式只保留开始会议按钮；录音会实时发送到云端服务，由云端完成转写、存储和纪要生成。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = cloudConfig.minimalMode,
                        onCheckedChange = { enabled -> viewModel.setMinimalMode(enabled) },
                    )
                }
                OutlinedTextField(
                    value = cloudBaseUrl,
                    onValueChange = {
                        cloudBaseUrl = it
                        cloudFieldsEdited = true
                    },
                    label = { Text("云端服务地址（如 http://192.168.1.23:20000）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cloudToken,
                    onValueChange = {
                        cloudToken = it
                        cloudFieldsEdited = true
                    },
                    label = { Text("设备令牌（DEVICE_TOKEN，可留空）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.saveCloudConfig(cloudBaseUrl, cloudToken)
                            cloudFieldsEdited = false
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("保存云端配置")
                    }
                    OutlinedButton(
                        onClick = { viewModel.testCloudConnection(cloudBaseUrl) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("测试连接")
                    }
                }
                cloudMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("连接失败")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            MeetingSectionCard(title = "会议分析 AI（OpenAI 兼容）") {
                var modelMenuExpanded by remember { mutableStateOf(false) }
                Text(
                    text = "用于录音结束后的会议纪要分析。默认连接局域网 Magpie：" +
                        "http://192.168.1.23:3425/v1，默认 DeepSeek 模型，可自行修改或从模型列表选择。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = aiBaseUrl,
                    onValueChange = {
                        aiBaseUrl = it
                        aiFieldsEdited = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Base URL") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = aiApiKey,
                    onValueChange = {
                        aiApiKey = it
                        aiFieldsEdited = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    value = aiModel,
                    onValueChange = {
                        aiModel = it
                        aiFieldsEdited = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型（例如 auto/deepseek-v4.1-flash）") },
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.loadMeetingModels(aiBaseUrl, aiApiKey, aiModel)
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !aiBusy,
                    ) {
                        Text(if (aiBusy) "请求中…" else "加载模型列表")
                    }
                    Button(
                        onClick = {
                            viewModel.testMeetingAi(aiBaseUrl, aiApiKey, aiModel)
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !aiBusy,
                    ) {
                        Text("测试连接")
                    }
                }
                if (availableModels.isNotEmpty()) {
                    Box {
                        OutlinedButton(
                            onClick = { modelMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("选择模型（${availableModels.size} 个）")
                        }
                        DropdownMenu(
                            expanded = modelMenuExpanded,
                            onDismissRequest = { modelMenuExpanded = false },
                        ) {
                            availableModels.forEach { modelName ->
                                DropdownMenuItem(
                                    text = { Text(modelName) },
                                    onClick = {
                                        aiModel = modelName
                                        aiFieldsEdited = true
                                        modelMenuExpanded = false
                                        viewModel.saveMeetingAiConfig(aiBaseUrl, aiApiKey, modelName)
                                    },
                                )
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        viewModel.saveMeetingAiConfig(aiBaseUrl, aiApiKey, aiModel)
                        aiFieldsEdited = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !aiBusy,
                ) {
                    Text("保存 AI 配置")
                }
                aiMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("连接失败") || message.startsWith("加载模型列表失败")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            MeetingSectionCard(title = "开始记录") {
                if (activeSession != null) {
                    Button(
                        onClick = { openActiveSession() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "会议进行中 · " +
                                formatMeetingDuration(activeSession.elapsedMs),
                        )
                    }
                    Text(
                        text = "录音服务正在后台运行，点击返回会议控制页。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val ready = modelStatus?.isReady == true && selectedModelKind != null
                    Button(
                        onClick = onStartClick,
                        enabled = ready,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (ready && selectedModelKind != null) {
                                "开始记录 · ${dialect.chipLabel} · ${selectedModelKind.shortName}"
                            } else {
                                "开始记录（请先准备模型）"
                            },
                        )
                    }
                    if (!ready) {
                        Text(
                            text = if (selectedModelKind == null) {
                                "请切换到旗舰档并下载 Fun-ASR-Nano 模型。"
                            } else {
                                "请先下载「${selectedModelKind.shortName}」语音模型，再开始会议。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        text = "开始时会请求录音与通知权限。录音过程中实时转写并显示段落；" +
                            "结束后只需分离说话人并生成纪要，完成后自动打开详情。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            MeetingSectionCard(title = "最近会议") {
                if (meetings.isEmpty()) {
                    Text(
                        text = "还没有会议记录。完成一次会议后，录音、转写和纪要会保存在这里。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    meetings.forEach { meeting ->
                        MeetingListItem(
                            meeting = meeting,
                            onClick = { onOpenDetail(meeting.id) },
                        )
                    }
                }
                storageStats?.let { stats ->
                    Text(
                        text = "存储：${stats.meetingCount} 场 · " +
                            "已用 ${formatMeetingSize(stats.totalBytes)} · " +
                            "可用 ${formatMeetingSize(stats.availableBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveSessionBanner(
    session: MeetingSessionState,
    onClick: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "会议进行中 · ${formatMeetingDuration(session.elapsedMs)}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    text = "${session.dialect.displayName} · ${meetingPhaseLabel(session.phase)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
            Text(
                text = "进入",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun MeetingModelCard(
    modelKind: MeetingModelKind,
    status: AsrModelStatus,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit,
) {
    val successColor = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val statusColor = when (status.phase) {
        AsrModelPhase.READY -> successColor
        AsrModelPhase.ERROR -> MaterialTheme.colorScheme.error
        AsrModelPhase.DOWNLOADING,
        AsrModelPhase.VERIFYING,
        AsrModelPhase.EXTRACTING,
        -> MaterialTheme.colorScheme.primary

        AsrModelPhase.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    MeetingSectionCard(title = "当前模型 · ${modelKind.displayName}") {
        Text(
            text = modelDescription(modelKind),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusDot(color = statusColor)
            Spacer(Modifier.width(8.dp))
            Text(
                text = asrPhaseLabel(status.phase),
                style = MaterialTheme.typography.bodyLarge,
                color = statusColor,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = modelSizeHint(modelKind),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (status.isBusyPhase()) {
            LinearProgressIndicator(
                progress = { status.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = status.message ?: "正在处理…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = status.message ?: when (status.phase) {
                    AsrModelPhase.READY ->
                        "已安装 · ${formatMeetingSize(status.installedBytes)}"

                    AsrModelPhase.ERROR -> "下载或安装失败，可重试"
                    else -> "尚未下载，不会自动下载"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (status.phase == AsrModelPhase.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (status.isBusyPhase()) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                    Text("取消下载")
                }
            } else {
                Button(
                    onClick = onDownload,
                    modifier = Modifier.weight(1f),
                    enabled = status.phase != AsrModelPhase.READY,
                ) {
                    Text(if (status.phase == AsrModelPhase.ERROR) "重新下载" else "下载模型")
                }
                OutlinedButton(onClick = onVerify, modifier = Modifier.weight(1f)) {
                    Text("重新校验")
                }
            }
        }

        if (modelKind == MeetingModelKind.MANDARIN) {
            Text(
                text = "普通话轻量模型与手机助手的语音输入共享，不能在会议页删除。" +
                    "如需管理，请到手机助手设置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (status.phase == AsrModelPhase.READY ||
            status.phase == AsrModelPhase.ERROR
        ) {
            TextButton(onClick = onDelete) {
                Text("删除${modelKind.shortName}模型", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun MeetingDiarizationCard(
    status: com.yyh.aimeeting.meeting.DiarizationModelStatus,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit,
) {
    val successColor = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val statusColor = when (status.phase) {
        DiarizationModelPhase.READY -> successColor
        DiarizationModelPhase.ERROR -> MaterialTheme.colorScheme.error
        DiarizationModelPhase.DOWNLOADING,
        DiarizationModelPhase.VERIFYING,
        DiarizationModelPhase.EXTRACTING,
        -> MaterialTheme.colorScheme.primary

        DiarizationModelPhase.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    MeetingSectionCard(title = "说话人分离模型") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusDot(color = statusColor)
            Spacer(Modifier.width(8.dp))
            Text(
                text = diarizationPhaseLabel(status.phase),
                style = MaterialTheme.typography.bodyLarge,
                color = statusColor,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "约 30 MB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (status.isBusy) {
            LinearProgressIndicator(
                progress = { status.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = status.message ?: "正在处理…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = status.message ?: if (status.isReady) {
                    "已就绪 · ${formatMeetingSize(status.installedBytes)}"
                } else {
                    "未下载。不下载也可以录音，只是不会区分说话人。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (status.phase == DiarizationModelPhase.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (status.isBusy) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                    Text("取消下载")
                }
            } else {
                Button(
                    onClick = onDownload,
                    modifier = Modifier.weight(1f),
                    enabled = !status.isReady,
                ) {
                    Text(if (status.phase == DiarizationModelPhase.ERROR) "重新下载" else "下载模型")
                }
                OutlinedButton(onClick = onVerify, modifier = Modifier.weight(1f)) {
                    Text("校验")
                }
            }
        }

        if ((status.phase == DiarizationModelPhase.READY ||
                status.phase == DiarizationModelPhase.ERROR) &&
            !status.isBusy
        ) {
            TextButton(onClick = onDelete) {
                Text("删除说话人分离模型", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun MeetingListItem(
    meeting: MeetingListEntry,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = meeting.title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = meeting.dialect.displayName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "${formatMeetingDateTime(meeting.createdAt)} · " +
                    formatMeetingDuration(meeting.durationMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "${meeting.speakerCount} 位说话人",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = when {
                        meeting.hasSummary -> "纪要已生成"
                        meeting.phase == MeetingPhase.FINALIZING -> "正在生成纪要"
                        meeting.phase == MeetingPhase.FAILED -> "处理失败"
                        else -> "暂无纪要"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when (meeting.phase) {
                        MeetingPhase.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            meeting.summaryPreview?.let { preview ->
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DialectGroupRow(
    group: MeetingDialectGroup,
    selected: MeetingDialect,
    onSelect: (MeetingDialect) -> Unit,
) {
    val options = remember(group) {
        MeetingDialect.values().filter { it.selectable && it.group == group }
    }
    if (options.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = group.label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                FilterChip(
                    selected = selected == option,
                    onClick = { onSelect(option) },
                    label = { Text(option.chipLabel) },
                )
            }
        }
    }
}

@Composable
private fun MeetingSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun StatusDot(color: Color) {
    androidx.compose.foundation.Canvas(modifier = Modifier.size(10.dp)) {
        drawCircle(color = color)
    }
}

private fun modelSizeHint(kind: MeetingModelKind): String = when (kind) {
    MeetingModelKind.FUNASR_NANO -> "约 265 MB"
    MeetingModelKind.MANDARIN -> "约 62 MB"
    MeetingModelKind.SICHUAN -> "约 78 MB"
    MeetingModelKind.CANTONESE -> "约 117 MB"
    MeetingModelKind.SENSE_VOICE -> "约 228 MB"
}

private fun modelDescription(kind: MeetingModelKind): String = when (kind) {
    MeetingModelKind.FUNASR_NANO ->
        "旗舰档 Fun-ASR-Nano：支持吴语、粤语、闽语、客家话、赣语、湘语、晋语 7 大方言，" +
            "覆盖 26 个地区口音，针对远场/噪声会议优化；下载约 265MB，建议 8GB+ 内存。"

    MeetingModelKind.SICHUAN ->
        "四川口音兼容：中文 Paraformer 通用模型，速度较快，对四川口音普通话效果较好，" +
            "不是专门的四川话声学模型；会议详情页可用旗舰 Fun-ASR-Nano 重新转写对比。"

    MeetingModelKind.CANTONESE -> "中端档粤语轻量模型（Wenet CTC，离线）。"
    MeetingModelKind.MANDARIN -> "中端档普通话轻量流式模型。"
    MeetingModelKind.SENSE_VOICE -> "旧版 SenseVoice 通用高精度模型，仅用于兼容旧会议。"
}
