package com.example.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import com.example.MainActivity
import com.example.R

/**
 * Play-policy-compliant `dataSync` ForegroundService that keeps active AI streaming
 * connections and Room/memory persistence alive when the user presses Home, switches apps,
 * or locks the screen mid-generation.
 *
 * Automatically stops itself the instant all active chat generations finish.
 */
class ChatGenerationForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 0) ?: 0
        if (activeCount <= 0) {
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }

        val primaryBotId = intent?.getStringExtra(EXTRA_PRIMARY_BOT_ID).orEmpty()
        val primaryBotName = intent?.getStringExtra(EXTRA_PRIMARY_BOT_NAME).orEmpty().ifBlank { "Karakter" }

        ensureChannel(this)
        val notification = buildNotification(
            activeCount = activeCount,
            primaryBotId = primaryBotId,
            primaryBotName = primaryBotName
        )

        try {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "startForeground failed: ${e.message}")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ dataSync foreground timeout compliance
        stopForegroundSafely()
        stopSelf()
    }

    override fun onDestroy() {
        stopForegroundSafely()
        super.onDestroy()
    }

    private fun stopForegroundSafely() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(
        activeCount: Int,
        primaryBotId: String,
        primaryBotName: String
    ): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            if (primaryBotId.isNotBlank()) {
                action = MainActivity.ACTION_OPEN_CHAT
                putExtra(MainActivity.EXTRA_BOT_ID, primaryBotId)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            launchIntent,
            pendingIntentFlags
        )

        val title = if (activeCount <= 1) {
            "$primaryBotName yanıt yazıyor..."
        } else {
            "$activeCount sohbette yanıt hazırlanıyor..."
        }
        val subtitle = "Uygulamadan çıksan bile yanıt arka planda tamamlanır."

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    companion object {
        private const val TAG = "ChatGenFgService"
        private const val CHANNEL_ID = "chat_generation_active"
        private const val NOTIFICATION_ID = 41092

        private const val ACTION_SYNC_STATE = "com.example.work.ACTION_SYNC_CHAT_GENERATION"
        private const val ACTION_STOP = "com.example.work.ACTION_STOP_CHAT_GENERATION"
        private const val EXTRA_ACTIVE_COUNT = "extra_active_count"
        private const val EXTRA_PRIMARY_BOT_ID = "extra_primary_bot_id"
        private const val EXTRA_PRIMARY_BOT_NAME = "extra_primary_bot_name"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) != null) return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Aktif Yanıt Üretimi",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Uygulama arka plandayken AI yanıtlarının kesintisiz tamamlanmasını sağlar."
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
        }

        /**
         * Starts, updates, or stops the foreground service safely.
         * Swallows Android 12–15 `ForegroundServiceStartNotAllowedException` so a background
         * retry or race can never crash the app.
         */
        fun syncState(
            context: Context,
            activeCount: Int,
            primaryBotId: String,
            primaryBotName: String
        ) {
            val appCtx = context.applicationContext
            try {
                if (activeCount <= 0) {
                    appCtx.stopService(Intent(appCtx, ChatGenerationForegroundService::class.java))
                    return
                }
                ensureChannel(appCtx)
                val intent = Intent(appCtx, ChatGenerationForegroundService::class.java).apply {
                    action = ACTION_SYNC_STATE
                    putExtra(EXTRA_ACTIVE_COUNT, activeCount)
                    putExtra(EXTRA_PRIMARY_BOT_ID, primaryBotId)
                    putExtra(EXTRA_PRIMARY_BOT_NAME, primaryBotName)
                }
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "syncState ignored (${e.javaClass.simpleName}): ${e.message}")
                }
            }
        }
    }
}
