package com.yyh.aimeeting.cloud

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yyh.aimeeting.MainActivity
import com.yyh.aimeeting.R

/** Silent foreground notification for cloud minimal-mode meetings. */
object CloudMeetingNotification {

    const val CHANNEL_ID: String = "meeting_cloud_recording"
    const val NOTIFICATION_ID: Int = 4102

    private const val CHANNEL_NAME = "云端会议"
    private const val CHANNEL_DESCRIPTION = "极简模式云端会议录音期间的常驻通知，无声音和震动"
    private const val REQUEST_CONTENT = 200
    private const val REQUEST_STOP = 201

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = CHANNEL_DESCRIPTION
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    fun build(
        context: Context,
        phase: CloudMeetingPhase,
        elapsedMs: Long,
    ): Notification {
        ensureChannel(context)
        val title = when (phase) {
            CloudMeetingPhase.CONNECTING -> "正在连接云端会议"
            CloudMeetingPhase.RECORDING -> "正在记录会议（云端）"
            CloudMeetingPhase.PAUSED -> "会议已暂停"
            CloudMeetingPhase.FINALIZING -> "正在整理会议"
            else -> "会议已结束"
        }
        val text = when (phase) {
            CloudMeetingPhase.CONNECTING -> "正在连接云端转写服务"
            CloudMeetingPhase.RECORDING -> "实时转写中，点击返回会议"
            CloudMeetingPhase.PAUSED -> "麦克风已释放，可继续或结束会议"
            CloudMeetingPhase.FINALIZING -> "云端正在生成会议纪要"
            else -> "会议已结束"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_ai)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (phase == CloudMeetingPhase.RECORDING) {
            builder.setUsesChronometer(true)
                .setChronometerCountDown(false)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis() - elapsedMs.coerceAtLeast(0L))
        } else {
            builder.setShowWhen(false)
        }
        if (phase == CloudMeetingPhase.RECORDING || phase == CloudMeetingPhase.PAUSED) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "结束",
                stopPendingIntent(context),
            )
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun notify(context: Context, phase: CloudMeetingPhase, elapsedMs: Long) {
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(NOTIFICATION_ID, build(context, phase, elapsedMs))
        }
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun contentIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun stopPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, CloudMeetingService::class.java)
            .setAction(CloudMeetingService.ACTION_STOP)
        return PendingIntent.getService(
            context,
            REQUEST_STOP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
