package com.pocketmic.app

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pocketmic.app.engine.EngineConfig
import com.pocketmic.app.engine.EngineSnapshot
import com.pocketmic.app.engine.EngineState
import com.pocketmic.app.engine.MicState
import com.pocketmic.app.engine.StreamEngine

/**
 * Foreground service only while the microphone is streaming. Stop releases AudioRecord, sockets,
 * Wi-Fi binding and stream locks, detaches an ordinary persistent notification with a Start
 * action, and then destroys this service. Tapping Start launches a fresh foreground-service
 * instance directly from the notification (a user-initiated notification action).
 */
class MicService : Service() {
    private data class NotificationContent(val text: String, val muted: Boolean, val running: Boolean)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var engine: StreamEngine? = null
    private var locks: StreamLocks? = null
    private var wifi: WifiBinding? = null
    private var shownNotification: NotificationContent? = null

    private val refreshTick = object : Runnable {
        override fun run() {
            publish()
            mainHandler.postDelayed(this, UI_REFRESH_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.channel_name))
            .setDescription(getString(R.string.channel_description))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start()
            ACTION_MUTE -> engine?.setMuted(true)
            ACTION_UNMUTE -> engine?.setMuted(false)
            ACTION_STOP -> stopStreaming(startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        releaseStreaming()
        super.onDestroy()
    }

    private fun start() {
        if (engine != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopWithIdleNotification()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            AppState.publish(MicStatus(running = false,
                startError = getString(R.string.error_mic_unavailable)))
            stopWithIdleNotification()
            return
        }

        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(startingContent()), type)
        } catch (e: IllegalStateException) {
            failStart(e)
            return
        } catch (e: SecurityException) {
            failStart(e)
            return
        }

        val settings = AppSettings(this)
        val config = EngineConfig(settings.phoneId, settings.phoneName, settings.port)
        val newEngine = StreamEngine(config, MicCapture(this, settings.micMode))
        newEngine.listener = { mainHandler.post(::publish) }
        engine = newEngine
        locks = StreamLocks(this).also { it.acquire() }
        wifi = WifiBinding(this, onChange = newEngine::rebind).also { it.start() }
        newEngine.start()
        mainHandler.removeCallbacks(refreshTick)
        mainHandler.post(refreshTick)
        shownNotification = null
        showNotification(startingContent())
    }

    private fun releaseStreaming() {
        mainHandler.removeCallbacks(refreshTick)
        engine?.let {
            it.listener = null
            it.stop()
        }
        engine = null
        wifi?.stop()
        wifi = null
        locks?.release()
        locks = null
        if (AppState.status.running) AppState.publish(MicStatus.OFF)
    }

    private fun stopStreaming(startId: Int) {
        releaseStreaming()
        stopWithIdleNotification(startId)
    }

    /**
     * Detaches the existing foreground notification so it remains as a normal notification.
     * The service then exits: no AudioRecord, worker, socket, wake lock or resident service remains.
     */
    private fun stopWithIdleNotification(startId: Int? = null) {
        val notification = buildNotification(offContent())
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        } else {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        }
        shownNotification = offContent()
        if (startId != null) stopSelf(startId) else stopSelf()
    }

    private fun failStart(e: RuntimeException) {
        Log.e(TAG, "Android refused to start the microphone service", e)
        val reason = e.message ?: e.javaClass.simpleName
        AppState.publish(MicStatus(running = false,
            startError = getString(R.string.error_service_start, reason)))
        stopWithIdleNotification()
    }

    private fun publish() {
        val snapshot = engine?.snapshot() ?: return
        AppState.publish(MicStatus(running = true, engine = snapshot))
        showNotification(contentFor(snapshot))
    }

    private fun contentFor(snapshot: EngineSnapshot) = NotificationContent(
        text = when {
            snapshot.mic == MicState.UNAVAILABLE -> getString(R.string.notification_mic_unavailable)
            snapshot.mic == MicState.SILENCED -> getString(R.string.notification_mic_silenced)
            snapshot.state == EngineState.STREAMING -> getString(R.string.notification_streaming, snapshot.pcName)
            snapshot.networkError != null -> getString(R.string.notification_network_problem)
            else -> getString(R.string.notification_waiting)
        },
        muted = snapshot.muted,
        running = true,
    )

    private fun startingContent() = NotificationContent(
        getString(R.string.notification_waiting), muted = false, running = true,
    )

    private fun offContent() = NotificationContent(
        getString(R.string.notification_stopped), muted = false, running = false,
    )

    private fun showNotification(content: NotificationContent) {
        if (content == shownNotification) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(content))
        shownNotification = content
    }

    private fun buildNotification(content: NotificationContent): Notification {
        val openApp = PendingIntent.getActivity(
            this, REQUEST_OPEN,
            Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content.text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (content.running) {
            val muteAction = if (content.muted) {
                NotificationCompat.Action(R.drawable.ic_mic, getString(R.string.unmute),
                    actionIntent(ACTION_UNMUTE, REQUEST_UNMUTE))
            } else {
                NotificationCompat.Action(R.drawable.ic_mic_off, getString(R.string.mute),
                    actionIntent(ACTION_MUTE, REQUEST_MUTE))
            }
            builder.addAction(muteAction)
            builder.addAction(NotificationCompat.Action(R.drawable.ic_stop, getString(R.string.stop),
                actionIntent(ACTION_STOP, REQUEST_STOP)))
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        } else {
            val startPendingIntent = PendingIntent.getForegroundService(
                this, REQUEST_START, intent(this, ACTION_START),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(NotificationCompat.Action(
                R.drawable.ic_mic, getString(R.string.start), startPendingIntent,
            ))
        }
        return builder.build()
    }

    private fun actionIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(this, requestCode, intent(this, action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object {
        const val ACTION_START = "com.pocketmic.app.action.START"
        const val ACTION_START_FROM_NOTIFICATION = "com.pocketmic.app.action.START_FROM_NOTIFICATION"
        const val ACTION_MUTE = "com.pocketmic.app.action.MUTE"
        const val ACTION_UNMUTE = "com.pocketmic.app.action.UNMUTE"
        const val ACTION_STOP = "com.pocketmic.app.action.STOP"

        fun intent(context: Context, action: String): Intent =
            Intent(context, MicService::class.java).setAction(action)

        private const val TAG = "PocketMic"
        private const val CHANNEL_ID = "mic_status"
        private const val NOTIFICATION_ID = 1
        private const val UI_REFRESH_MS = 1_000L
        private const val REQUEST_OPEN = 0
        private const val REQUEST_START = 4
        private const val REQUEST_MUTE = 1
        private const val REQUEST_UNMUTE = 2
        private const val REQUEST_STOP = 3
    }
}
