package com.yyh.aimeeting.ui.meeting

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yyh.aimeeting.cloud.CloudMeetingBus
import com.yyh.aimeeting.cloud.CloudMeetingPhase
import com.yyh.aimeeting.cloud.CloudMeetingService
import com.yyh.aimeeting.cloud.CloudMeetingState
import kotlinx.coroutines.launch

/**
 * Minimal cloud mode: the home screen only shows a start-meeting button. During a meeting it
 * displays the timer and live transcript returned by the cloud service, then the generated summary.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MinimalCloudScreen(
    config: CloudConfig,
    snackbarHostState: SnackbarHostState,
    onExitMinimal: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by CloudMeetingBus.state.collectAsStateWithLifecycle()

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun showMessage(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    fun startMeeting() {
        if (config.baseUrl.isBlank()) {
            showMessage("请先在普通模式的“云端极简模式”中配置云端服务地址")
            return
        }
        CloudMeetingBus.clear()
        CloudMeetingService.start(context, config.baseUrl, config.token)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (requiredPermissions.all { permission -> grants[permission] == true }) {
            startMeeting()
        } else {
            showMessage("需要录音和通知权限才能开始云端会议")
        }
    }

    fun onStartClick() {
        if (CloudMeetingBus.isActive) return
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

    val active = state.phase == CloudMeetingPhase.CONNECTING ||
        state.phase == CloudMeetingPhase.RECORDING ||
        state.phase == CloudMeetingPhase.PAUSED ||
        state.phase == CloudMeetingPhase.FINALIZING
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("会议助手") },
                actions = {
                    if (!active) {
                        TextButton(onClick = onExitMinimal) { Text("退出极简") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (state.phase) {
                CloudMeetingPhase.IDLE -> MinimalStartContent(
                    baseUrl = config.baseUrl,
                    onStart = ::onStartClick,
                )

                CloudMeetingPhase.CONNECTING -> MinimalConnectingContent(
                    onCancel = { CloudMeetingService.stop(context) },
                )

                CloudMeetingPhase.RECORDING,
                CloudMeetingPhase.PAUSED,
                -> MinimalRecordingContent(
                    state = state,
                    onPause = { CloudMeetingService.pause(context) },
                    onResume = { CloudMeetingService.resume(context) },
                    onStop = { CloudMeetingService.stop(context) },
                )

                CloudMeetingPhase.FINALIZING -> MinimalFinalizingContent(state = state)

                CloudMeetingPhase.COMPLETED -> MinimalCompletedContent(
                    state = state,
                    onNewMeeting = { CloudMeetingBus.clear() },
                    onExit = {
                        CloudMeetingBus.clear()
                        onExitMinimal()
                    },
                )

                CloudMeetingPhase.FAILED -> MinimalFailedContent(
                    state = state,
                    onBack = { CloudMeetingBus.clear() },
                    onExit = {
                        CloudMeetingBus.clear()
                        onExitMinimal()
                    },
                )
            }
        }
    }
}

@Composable
private fun MinimalStartContent(
    baseUrl: String,
    onStart: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "云端会议",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "录音、实时转写与会议纪要由云端服务处理",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(36.dp))
        Button(
            onClick = onStart,
            modifier = Modifier
                .fillMaxWidth()
                .height(88.dp),
        ) {
            Text("开始会议", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "云端地址：$baseUrl",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun MinimalConnectingContent(onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text("正在连接云端…", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick = onCancel) { Text("取消") }
    }
}

@Composable
private fun MinimalRecordingContent(
    state: CloudMeetingState,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (state.phase == CloudMeetingPhase.PAUSED) "已暂停" else "正在录音（云端）",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = formatMeetingDuration(state.elapsedMs),
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = state.statusText.ifBlank { "实时转写中" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.model?.let { model ->
                    Text(
                        text = "云端模型：$model",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.phase == CloudMeetingPhase.RECORDING) {
                OutlinedButton(onClick = onPause, modifier = Modifier.weight(1f)) {
                    Text("暂停")
                }
            } else {
                Button(onClick = onResume, modifier = Modifier.weight(1f)) {
                    Text("继续")
                }
            }
            Button(onClick = onStop, modifier = Modifier.weight(1f)) {
                Text("结束会议")
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("实时转写", style = MaterialTheme.typography.titleSmall)
                val scroll = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val visible = state.segments.takeLast(30)
                    if (visible.isEmpty() && state.partialText.isBlank()) {
                        Text(
                            text = "正在等待云端返回转写…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    visible.forEach { segment ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "[${formatMeetingDuration(segment.startMs)}]",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = segment.text,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (state.partialText.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "[…]",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = state.partialText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                if (state.segments.isNotEmpty()) {
                    Text(
                        text = "已转写 ${state.segments.size} 段",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MinimalFinalizingContent(state: CloudMeetingState) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("正在整理会议", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        Text(
            text = state.statusText.ifBlank { "正在生成会议纪要…" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MinimalCompletedContent(
    state: CloudMeetingState,
    onNewMeeting: () -> Unit,
    onExit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "会议已保存到云端",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "时长 ${formatMeetingDuration(state.elapsedMs)} · 转写 ${state.segments.size} 段",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.statusText.isBlank()) {
                    Text(
                        text = state.statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("会议纪要", style = MaterialTheme.typography.titleSmall)
                val summary = state.summary
                if (!summary.isNullOrBlank()) {
                    Text(text = summary, style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        text = "云端未生成纪要（${state.summaryStatus ?: "未配置"}），可在管理后台查看完整转写。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Button(onClick = onNewMeeting, modifier = Modifier.fillMaxWidth()) {
            Text("开始新会议")
        }
        OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
            Text("退出极简模式")
        }
    }
}

@Composable
private fun MinimalFailedContent(
    state: CloudMeetingState,
    onBack: () -> Unit,
    onExit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("会议失败", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = state.error ?: "未知错误",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("返回")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
            Text("退出极简模式")
        }
    }
}
