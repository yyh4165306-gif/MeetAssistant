package com.yyh.aimeeting.cloud

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yyh.aimeeting.AiMeetingApp
import com.yyh.aimeeting.cloudv2.CloudDeviceIdentity
import com.yyh.aimeeting.debug.AppLog
import com.yyh.aimeeting.meeting.MeetingAudioRecorder
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Foreground service for minimal (cloud) mode.
 *
 * It creates a cloud meeting over HTTP, opens a WebSocket, streams captured PCM16 audio, shows
 * live segments from the cloud, and waits for the cloud-generated summary after stop.
 */
class CloudMeetingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var app: AiMeetingApp

    @Volatile
    private var phase: CloudMeetingPhase = CloudMeetingPhase.IDLE
    private var meetingId: String? = null
    private var meetingTitle: String = ""
    private var baseUrl: String = ""
    private var deviceToken: String = ""

    private var recorder: MeetingAudioRecorder? = null
    private var webSocket: WebSocket? = null
    private var httpClient: OkHttpClient? = null
    private var tempFile: File? = null
    private var timerJob: Job? = null
    private var stopTimeoutJob: Job? = null

    private var startedAtElapsed: Long = 0L
    private var pausedAtElapsed: Long = 0L
    private var accumulatedPausedMs: Long = 0L

    @Volatile
    private var stopRequested: Boolean = false
    @Volatile
    private var doneReceived: Boolean = false
    @Volatile
    private var destroyed: Boolean = false
    private var foregroundStarted: Boolean = false

    override fun onCreate() {
        super.onCreate()
        app = application as AiMeetingApp
        CloudMeetingNotification.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopMeeting()
            ACTION_PAUSE -> pauseMeeting()
            ACTION_RESUME -> resumeMeeting()
            else -> stopSelf()
        }
        if (!foregroundStarted && phase == CloudMeetingPhase.IDLE && !stopRequested) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        if (phase == CloudMeetingPhase.CONNECTING ||
            phase == CloudMeetingPhase.RECORDING ||
            phase == CloudMeetingPhase.PAUSED ||
            phase == CloudMeetingPhase.FINALIZING
        ) {
            CloudMeetingBus.update {
                it.copy(
                    phase = CloudMeetingPhase.FAILED,
                    statusText = "云端会议已中断",
                    error = "云端会议服务被系统终止",
                )
            }
        }
        cleanupResources()
        CloudMeetingNotification.cancel(this)
        scope.cancel()
        ioScope.cancel()
        super.onDestroy()
    }

    private fun handleStart(intent: Intent) {
        if (phase != CloudMeetingPhase.IDLE) {
            updateNotification()
            return
        }
        baseUrl = intent.getStringExtra(EXTRA_BASE_URL).orEmpty().trim().trimEnd('/')
        deviceToken = intent.getStringExtra(EXTRA_TOKEN).orEmpty().trim()
        if (baseUrl.isBlank()) {
            failStart("未配置云端服务地址")
            return
        }
        val missing = missingPermissions()
        if (missing != null) {
            failStart(missing)
            return
        }
        if (!startForegroundSafely()) {
            failStart("无法启动云端会议前台服务")
            return
        }
        phase = CloudMeetingPhase.CONNECTING
        CloudMeetingBus.set(
            CloudMeetingState(
                phase = CloudMeetingPhase.CONNECTING,
                statusText = "正在连接云端…",
            ),
        )
        ioScope.launch {
            try {
                connectAndStream()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLog.e(TAG, "连接云端会议失败: ${error.message}", error)
                failFromBackground("连接云端失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    private fun missingPermissions(): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "缺少录音权限，请先授予麦克风权限"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "缺少通知权限，云端会议需要显示常驻通知"
        }
        return null
    }

    private fun connectAndStream() {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        httpClient = client
        val title = defaultTitle()
        val body = CloudJson.encodeToString(CloudCreateRequest(title = title))
            .toRequestBody(JSON_MEDIA_TYPE)
        val createBuilder = Request.Builder()
            .url("$baseUrl/api/v1/meetings")
            .post(body)
        if (deviceToken.isNotBlank()) {
            createBuilder.header("X-Device-Token", deviceToken)
        } else {
            val identity = CloudDeviceIdentity(this)
            createBuilder.header("X-Device-Id", identity.deviceId)
            createBuilder.header("X-Device-Secret", identity.deviceSecret)
        }
        val created = client.newCall(createBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("云端创建会议失败 HTTP ${response.code}")
            }
            val text = response.body?.string().orEmpty()
            CloudJson.decodeFromString<CloudCreateResponse>(text)
        }
        meetingId = created.id
        meetingTitle = created.title ?: title
        val wsUrl = buildWebSocketUrl(baseUrl, created.websocket_path)
        AppLog.i(TAG, "云端会议已创建 id=${created.id} ws=$wsUrl")
        val wsBuilder = Request.Builder().url(wsUrl)
        if (deviceToken.isNotBlank()) {
            wsBuilder.header("X-Device-Token", deviceToken)
        } else {
            val identity = CloudDeviceIdentity(this)
            wsBuilder.header("X-Device-Id", identity.deviceId)
            wsBuilder.header("X-Device-Secret", identity.deviceSecret)
        }
        webSocket = client.newWebSocket(wsBuilder.build(), socketListener)
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            AppLog.i(TAG, "云端 WebSocket 已连接 id=${meetingId ?: "-"}")
            ioScope.launch {
                try {
                    startRecorder()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    failFromBackground("麦克风启动失败：${error.message ?: error.javaClass.simpleName}")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { CloudJson.decodeFromString<CloudWsEvent>(text) }.getOrNull()
            if (event == null) {
                AppLog.w(TAG, "无法解析云端消息")
                return
            }
            handleEvent(event)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // The protocol only uses JSON text frames from server to phone.
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (doneReceived || phase == CloudMeetingPhase.COMPLETED || phase == CloudMeetingPhase.FAILED) return
            if (phase == CloudMeetingPhase.FINALIZING) {
                failFromBackground("云端在整理完成前关闭了连接")
            } else if (phase != CloudMeetingPhase.IDLE) {
                failFromBackground("云端连接已关闭（$code）")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (doneReceived || phase == CloudMeetingPhase.COMPLETED || phase == CloudMeetingPhase.FAILED) return
            AppLog.e(TAG, "云端 WebSocket 失败: ${t.message}", t)
            failFromBackground("云端连接失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun startRecorder() {
        if (stopRequested || phase != CloudMeetingPhase.CONNECTING) return
        val id = meetingId ?: return
        val dir = File(noBackupFilesDir, "cloud_tmp").apply { mkdirs() }
        val file = File(dir, "cloud_$id.wav")
        tempFile = file
        val newRecorder = MeetingAudioRecorder(
            outputFile = file,
            onError = { error ->
                failFromBackground("录音失败：${error.message ?: error.javaClass.simpleName}")
            },
            onAudioChunk = { samples, _, _ -> sendAudio(samples) },
        )
        newRecorder.start()
        recorder = newRecorder
        phase = CloudMeetingPhase.RECORDING
        startedAtElapsed = SystemClock.elapsedRealtime()
        pausedAtElapsed = 0L
        accumulatedPausedMs = 0L
        CloudMeetingBus.update {
            it.copy(
                phase = CloudMeetingPhase.RECORDING,
                meetingId = id,
                title = meetingTitle,
                elapsedMs = 0L,
                statusText = "实时转写中",
                error = null,
            )
        }
        startTimer()
        updateNotification()
        AppLog.i(TAG, "云端会议开始录音 id=$id")
    }

    private fun sendAudio(samples: ShortArray) {
        if (samples.isEmpty()) return
        val socket = webSocket ?: return
        val bytes = ByteArray(samples.size * 2)
        var index = 0
        for (sample in samples) {
            val value = sample.toInt()
            bytes[index++] = (value and 0xFF).toByte()
            bytes[index++] = ((value shr 8) and 0xFF).toByte()
        }
        if (!socket.send(bytes.toByteString())) {
            AppLog.w(TAG, "云端音频发送失败或发送队列已满")
        }
    }

    private fun handleEvent(event: CloudWsEvent) {
        when (event.type) {
            "status" -> handleStatus(event)
            "ready" -> {
                CloudMeetingBus.update {
                    it.copy(
                        model = event.model ?: it.model,
                        statusText = if (it.phase == CloudMeetingPhase.RECORDING) "实时转写中" else it.statusText,
                    )
                }
            }

            "partial" -> {
                CloudMeetingBus.update { it.copy(partialText = event.text.orEmpty()) }
            }

            "segment" -> {
                val text = event.text.orEmpty().trim()
                if (text.isNotEmpty()) {
                    val segment = CloudTranscriptSegment(
                        id = event.id,
                        startMs = event.start_ms ?: 0L,
                        endMs = event.end_ms ?: 0L,
                        text = text,
                        speakerId = event.speaker_id,
                    )
                    CloudMeetingBus.update {
                        it.copy(
                            segments = it.segments + segment,
                            partialText = "",
                            model = event.model ?: it.model,
                        )
                    }
                }
            }

            "done" -> {
                doneReceived = true
                scope.launch { completeMeeting(event) }
            }

            "error" -> failFromBackground(event.message ?: "云端返回错误")
        }
    }

    private fun handleStatus(event: CloudWsEvent) {
        when (event.stage) {
            "loading_model" -> {
                CloudMeetingBus.update { it.copy(statusText = "云端正在加载模型…") }
            }

            "diarizing" -> {
                if (phase == CloudMeetingPhase.FINALIZING) {
                    CloudMeetingBus.update { it.copy(statusText = "正在区分说话人…") }
                }
            }

            "summarizing" -> {
                if (phase == CloudMeetingPhase.FINALIZING) {
                    CloudMeetingBus.update { it.copy(statusText = "正在生成会议纪要…") }
                }
            }

            "paused" -> {
                CloudMeetingBus.update { it.copy(phase = CloudMeetingPhase.PAUSED, statusText = "已暂停") }
            }

            "recording" -> {
                CloudMeetingBus.update { it.copy(phase = CloudMeetingPhase.RECORDING, statusText = "实时转写中") }
            }
        }
    }

    private fun completeMeeting(event: CloudWsEvent) {
        if (phase == CloudMeetingPhase.COMPLETED || phase == CloudMeetingPhase.FAILED) return
        stopTimeoutJob?.cancel()
        stopTimeoutJob = null
        val segments = if (event.segments.isNotEmpty()) {
            event.segments.map { dto ->
                CloudTranscriptSegment(
                    id = dto.id,
                    startMs = dto.start_ms,
                    endMs = dto.end_ms,
                    text = dto.text,
                    speakerId = dto.speaker_id,
                )
            }
        } else {
            CloudMeetingBus.state.value.segments
        }
        val duration = event.duration_ms ?: currentElapsedMs()
        val interrupted = event.status == "interrupted"
        phase = CloudMeetingPhase.COMPLETED
        CloudMeetingBus.set(
            CloudMeetingState(
                phase = CloudMeetingPhase.COMPLETED,
                meetingId = meetingId ?: event.meeting_id,
                title = meetingTitle,
                elapsedMs = duration,
                statusText = if (interrupted) "连接中断，云端已保存" else "会议已保存到云端",
                model = CloudMeetingBus.state.value.model,
                segments = segments,
                summary = event.summary,
                summaryStatus = event.summary_status,
                error = null,
            ),
        )
        AppLog.i(
            TAG,
            "云端会议完成 id=${meetingId ?: "-"} segments=${segments.size} " +
                "summary=${event.summary_status ?: "-"} duration=${duration}ms",
        )
        cleanupAndStop()
    }

    private fun stopMeeting() {
        when (phase) {
            CloudMeetingPhase.IDLE, CloudMeetingPhase.COMPLETED, CloudMeetingPhase.FAILED -> return
            CloudMeetingPhase.CONNECTING -> {
                // Cancelled before recording started.
                phase = CloudMeetingPhase.FAILED
                CloudMeetingBus.clear()
                cleanupAndStop()
                return
            }

            CloudMeetingPhase.FINALIZING -> return
            CloudMeetingPhase.RECORDING, CloudMeetingPhase.PAUSED -> Unit
        }
        if (stopRequested) return
        stopRequested = true
        timerJob?.cancel()
        timerJob = null
        runCatching { recorder?.stop() }
        recorder?.release()
        recorder = null
        val socket = webSocket
        val sent = socket?.send(STOP_JSON) ?: false
        if (!sent) {
            failMeeting("云端连接不可用，无法结束会议")
            return
        }
        phase = CloudMeetingPhase.FINALIZING
        CloudMeetingBus.update {
            it.copy(
                phase = CloudMeetingPhase.FINALIZING,
                statusText = "正在生成会议纪要…",
                elapsedMs = it.elapsedMs,
            )
        }
        switchToFinalizeForeground()
        stopTimeoutJob = scope.launch {
            delay(STOP_TIMEOUT_MS)
            if (phase == CloudMeetingPhase.FINALIZING) {
                failMeeting("等待云端整理超时，请稍后在管理后台查看")
            }
        }
        AppLog.i(TAG, "云端会议停止，等待整理 id=${meetingId ?: "-"}")
    }

    private fun pauseMeeting() {
        if (phase != CloudMeetingPhase.RECORDING) return
        recorder?.pause()
        pausedAtElapsed = SystemClock.elapsedRealtime()
        phase = CloudMeetingPhase.PAUSED
        sendJson(PAUSE_JSON)
        CloudMeetingBus.update {
            it.copy(phase = CloudMeetingPhase.PAUSED, statusText = "已暂停")
        }
        updateNotification()
    }

    private fun resumeMeeting() {
        if (phase != CloudMeetingPhase.PAUSED) return
        val now = SystemClock.elapsedRealtime()
        accumulatedPausedMs += (now - pausedAtElapsed).coerceAtLeast(0L)
        pausedAtElapsed = 0L
        try {
            recorder?.resume()
        } catch (error: Throwable) {
            failMeeting("恢复录音失败：${error.message ?: error.javaClass.simpleName}")
            return
        }
        phase = CloudMeetingPhase.RECORDING
        sendJson(RESUME_JSON)
        CloudMeetingBus.update {
            it.copy(phase = CloudMeetingPhase.RECORDING, statusText = "实时转写中")
        }
        updateNotification()
    }

    private fun sendJson(payload: String): Boolean = webSocket?.send(payload) ?: false

    private fun failFromBackground(message: String) {
        scope.launch { failMeeting(message) }
    }

    private fun failMeeting(message: String) {
        if (phase == CloudMeetingPhase.COMPLETED || phase == CloudMeetingPhase.FAILED) return
        phase = CloudMeetingPhase.FAILED
        CloudMeetingBus.update {
            it.copy(
                phase = CloudMeetingPhase.FAILED,
                statusText = "会议失败",
                error = message,
            )
        }
        AppLog.e(TAG, "云端会议失败: $message")
        cleanupAndStop()
    }

    private fun failStart(message: String) {
        AppLog.e(TAG, "云端会议启动失败：$message")
        phase = CloudMeetingPhase.FAILED
        CloudMeetingBus.set(
            CloudMeetingState(
                phase = CloudMeetingPhase.FAILED,
                statusText = "会议失败",
                error = message,
            ),
        )
        cleanupAndStop()
    }

    private fun cleanupAndStop() {
        stopRequested = true
        timerJob?.cancel()
        timerJob = null
        stopTimeoutJob?.cancel()
        stopTimeoutJob = null
        recorder?.let { active ->
            runCatching { active.stop() }
            active.release()
        }
        recorder = null
        webSocket?.let { socket ->
            runCatching { socket.close(1000, "done") }
        }
        webSocket = null
        httpClient?.let { client ->
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
        httpClient = null
        tempFile?.let { file -> runCatching { file.delete() } }
        tempFile = null
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        CloudMeetingNotification.cancel(this)
        if (!destroyed) stopSelf()
    }

    private fun cleanupResources() {
        timerJob?.cancel()
        timerJob = null
        stopTimeoutJob?.cancel()
        stopTimeoutJob = null
        recorder?.let { active ->
            runCatching { active.stop() }
            active.release()
        }
        recorder = null
        webSocket?.let { socket -> runCatching { socket.close(1000, "destroy") } }
        webSocket = null
        httpClient?.let { client ->
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
        httpClient = null
        tempFile?.let { file -> runCatching { file.delete() } }
        tempFile = null
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                val elapsed = currentElapsedMs()
                CloudMeetingBus.update { state ->
                    if (state.phase == CloudMeetingPhase.RECORDING ||
                        state.phase == CloudMeetingPhase.PAUSED
                    ) {
                        state.copy(elapsedMs = elapsed)
                    } else {
                        state
                    }
                }
                delay(TIMER_INTERVAL_MS)
            }
        }
    }

    private fun currentElapsedMs(): Long {
        val now = SystemClock.elapsedRealtime()
        return when (phase) {
            CloudMeetingPhase.RECORDING ->
                (now - startedAtElapsed - accumulatedPausedMs).coerceAtLeast(0L)

            CloudMeetingPhase.PAUSED ->
                (pausedAtElapsed - startedAtElapsed - accumulatedPausedMs).coerceAtLeast(0L)

            else -> 0L
        }
    }

    @SuppressLint("MissingPermission")
    private fun startForegroundSafely(): Boolean {
        val notification = CloudMeetingNotification.build(
            context = this,
            phase = CloudMeetingPhase.CONNECTING,
            elapsedMs = 0L,
        )
        return try {
            ServiceCompat.startForeground(
                this,
                CloudMeetingNotification.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            foregroundStarted = true
            true
        } catch (error: Throwable) {
            AppLog.e(TAG, "启动云端会议前台服务失败", error)
            false
        }
    }

    private fun switchToFinalizeForeground() {
        val notification = CloudMeetingNotification.build(
            context = this,
            phase = CloudMeetingPhase.FINALIZING,
            elapsedMs = 0L,
        )
        try {
            ServiceCompat.startForeground(
                this,
                CloudMeetingNotification.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            foregroundStarted = true
        } catch (error: Throwable) {
            AppLog.w(TAG, "切换云端整理前台类型失败: ${error.message}")
            updateNotification()
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        CloudMeetingNotification.notify(this, phase, currentElapsedMs())
    }

    private fun defaultTitle(): String {
        val timestamp = SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date())
        return "会议 $timestamp"
    }

    companion object {
        private const val TAG = "CloudMeetingService"
        private const val TIMER_INTERVAL_MS = 1_000L
        private const val STOP_TIMEOUT_MS = 900_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val STOP_JSON = """{"type":"stop"}"""
        private const val PAUSE_JSON = """{"type":"pause"}"""
        private const val RESUME_JSON = """{"type":"resume"}"""

        const val ACTION_START: String = "com.yyh.aimeeting.cloud.action.START"
        const val ACTION_STOP: String = "com.yyh.aimeeting.cloud.action.STOP"
        const val ACTION_PAUSE: String = "com.yyh.aimeeting.cloud.action.PAUSE"
        const val ACTION_RESUME: String = "com.yyh.aimeeting.cloud.action.RESUME"
        const val EXTRA_BASE_URL: String = "baseUrl"
        const val EXTRA_TOKEN: String = "token"

        fun start(context: Context, baseUrl: String, token: String) {
            val intent = Intent(context, CloudMeetingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BASE_URL, baseUrl)
                putExtra(EXTRA_TOKEN, token)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) = sendAction(context, ACTION_STOP)

        fun pause(context: Context) = sendAction(context, ACTION_PAUSE)

        fun resume(context: Context) = sendAction(context, ACTION_RESUME)

        private fun sendAction(context: Context, action: String) {
            val intent = Intent(context, CloudMeetingService::class.java).setAction(action)
            runCatching { context.startService(intent) }
        }

        internal fun buildWebSocketUrl(baseUrl: String, path: String): String {
            val wsBase = when {
                baseUrl.startsWith("https://", ignoreCase = true) -> "wss://" + baseUrl.substring(8)
                baseUrl.startsWith("http://", ignoreCase = true) -> "ws://" + baseUrl.substring(7)
                else -> baseUrl
            }
            val normalizedPath = if (path.startsWith("/")) path else "/$path"
            return wsBase.trimEnd('/') + normalizedPath
        }
    }
}
