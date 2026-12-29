package com.yyh.aimeeting

import android.app.Application
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.yyh.aimeeting.agent.OpenAiClient
import com.yyh.aimeeting.asr.AsrModelManager
import com.yyh.aimeeting.data.SettingsRepository
import com.yyh.aimeeting.debug.AppLog
import com.yyh.aimeeting.debug.CrashHandler
import com.yyh.aimeeting.meeting.DiarizationModelManager
import com.yyh.aimeeting.meeting.MeetingModelRegistry
import com.yyh.aimeeting.meeting.MeetingNotification
import com.yyh.aimeeting.meeting.MeetingProcessor
import com.yyh.aimeeting.meeting.MeetingRepository
import com.yyh.aimeeting.meeting.MeetingSummaryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AiMeetingApp : Application() {

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var asrModelManager: AsrModelManager
        private set

    lateinit var meetingModelRegistry: MeetingModelRegistry
        private set

    lateinit var diarizationModelManager: DiarizationModelManager
        private set

    lateinit var meetingRepository: MeetingRepository
        private set

    lateinit var meetingProcessor: MeetingProcessor
        private set

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        CrashHandler.install(this)

        asrModelManager = AsrModelManager(this)
        runCatching { asrModelManager.refresh() }
            .onFailure { AppLog.w("App", "ASR 模型状态刷新失败: ${it.message}") }

        meetingModelRegistry = MeetingModelRegistry(this, asrModelManager)
        diarizationModelManager = DiarizationModelManager(this)
        runCatching { diarizationModelManager.refresh() }
            .onFailure { AppLog.w("App", "说话人分离模型状态刷新失败: ${it.message}") }

        meetingRepository = MeetingRepository(this)
        val settingsRepository = SettingsRepository(this)
        meetingProcessor = MeetingProcessor(
            repository = meetingRepository,
            modelRegistry = meetingModelRegistry,
            diarizationModelManager = diarizationModelManager,
            summaryService = MeetingSummaryService(
                settingsRepository = settingsRepository,
                repository = meetingRepository,
                openAiClient = OpenAiClient(
                    logger = { message -> AppLog.d("MeetingSummary", message) },
                ),
            ),
        )

        AppLog.i(
            "App",
            "会议助手启动 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | " +
                "${Build.MANUFACTURER} ${Build.MODEL} | " +
                "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
        )
        // A process killed during a meeting can leave an ongoing foreground notification behind.
        // onCreate only runs on a fresh process, so any such notification is stale; a live service
        // posts its own notification again from startForeground.
        clearMeetingNotification()
        recoverInterruptedMeetings()
    }

    private fun clearMeetingNotification() {
        runCatching {
            NotificationManagerCompat.from(this).cancel(MeetingNotification.NOTIFICATION_ID)
        }
    }

    /**
     * Resumes meetings left in PREPARING/RECORDING/PAUSED/FINALIZING after the process died.
     * Application.onCreate only runs on a fresh process, so any such service is already gone.
     */
    private fun recoverInterruptedMeetings() {
        appScope.launch {
            val pending = runCatching { meetingRepository.recoverableMeetings() }
                .onFailure { AppLog.w("MeetingRecovery", "扫描未完成会议失败: ${it.message}") }
                .getOrDefault(emptyList())
            if (pending.isEmpty()) return@launch
            AppLog.w("MeetingRecovery", "发现 ${pending.size} 场未完成会议，开始恢复")
            for (meta in pending) {
                AppLog.i(
                    "MeetingRecovery",
                    "恢复会议 id=${meta.id} phase=${meta.phase} duration=${meta.durationMs}ms",
                )
                runCatching { meetingProcessor.process(meta.id) }
                    .onFailure {
                        AppLog.e("MeetingRecovery", "恢复会议失败 id=${meta.id}: ${it.message}", it)
                    }
                clearMeetingNotification()
            }
        }
    }
}
