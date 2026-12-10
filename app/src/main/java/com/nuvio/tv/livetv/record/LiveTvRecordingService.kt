package com.nuvio.tv.livetv.record

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale

/**
 * Keeps recordings going while the app is in the background: a foreground service (Android
 * shows a small "Recording" notification for it), with the box kept awake and Wi-Fi kept on.
 * Started when a recording starts, stopped when none are left.
 */
class LiveTvRecordingService : Service() {

    companion object {
        private const val TAG = "LiveTvRecordingService"
        private const val CHANNEL_ID = "livetv_recording"
        private const val NOTIFICATION_ID = 7341

        /**
         * Already running in the foreground. Each start makes Android wait, on the app's main
         * thread, for every settings save still going to storage; with storage busy (a fast
         * catch-up download) that froze the app, so a running service isn't started again.
         */
        @Volatile private var running = false

        @Volatile private var scanNotification = false
        fun start(context: Context, scanning: Boolean = false) {
            if (running && scanNotification == scanning) return
            val intent = Intent(context, LiveTvRecordingService::class.java).putExtra("commercialScan", scanning)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            }.onFailure {
                Log.w(TAG, "Couldn't start the recording service", it)
                com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording service couldn't be started: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        fun stop(context: Context) {
            running = false
            runCatching { context.stopService(Intent(context, LiveTvRecordingService::class.java)) }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * The app's screens leaving and coming back while a recording runs, with how Android ranks the
     * process at that moment. This service only exists during a recording, so these lines are the
     * leave-the-app trail for it.
     */
    private val activityLog = object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityStopped(activity: android.app.Activity) =
            report("App left the screen while recording (${activity.javaClass.simpleName}); process ${processImportance()}")
        override fun onActivityStarted(activity: android.app.Activity) =
            report("App back on screen while recording (${activity.javaClass.simpleName}); process ${processImportance()}")
        override fun onActivityDestroyed(activity: android.app.Activity) =
            report("Screen destroyed while recording (${activity.javaClass.simpleName})")
        override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
        override fun onActivityResumed(activity: android.app.Activity) = Unit
        override fun onActivityPaused(activity: android.app.Activity) = Unit
        override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
    }

    private fun processImportance(): String = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        "importance ${info.importance}"
    }.getOrDefault("importance unknown")

    override fun onTaskRemoved(rootIntent: Intent?) {
        report("App swiped away from recents while recording; process ${processImportance()}")
        super.onTaskRemoved(rootIntent)
    }

    /** Screen and power changes while the service runs, so a stopped recording can be lined up with them. */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> report("Screen turned off while recording")
                Intent.ACTION_SCREEN_ON -> report("Screen turned on while recording")
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                    report("Device idle mode now ${getSystemService(PowerManager::class.java)?.isDeviceIdleMode}")
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED ->
                    report("Power save mode now ${getSystemService(PowerManager::class.java)?.isPowerSaveMode}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { application.registerActivityLifecycleCallbacks(activityLog) }
        report("Recording service created; app process up ${processUpSeconds()} s")
        val power = getSystemService(PowerManager::class.java)
        report(
            "Recording service state: screen on ${power?.isInteractive}, " +
                "battery optimisation ignored ${power?.isIgnoringBatteryOptimizations(packageName)}, " +
                "standby bucket ${standbyBucket()}"
        )
        runCatching {
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { report("Recording service couldn't watch screen state: ${it.javaClass.simpleName}") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, withAppLocale().getString(R.string.iptv_guide_recordings), NotificationManager.IMPORTANCE_LOW).apply {
                description = withAppLocale().getString(R.string.iptv_rec_notif_recording_description)
                setShowBadge(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scanNotification = intent?.getBooleanExtra("commercialScan", false) == true
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(withAppLocale().getString(R.string.iptv_rec_notif_recording_title))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            running = true
            report("Recording service in the foreground")
        } catch (e: Exception) {
            // Not allowed right now (Android 12+ from the background): recording still runs while
            // the app is open.
            report("Recording service NOT in the foreground: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (wakeLock == null) {
            wakeLock = runCatching {
                (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nuvio:LiveTvRecording")
                    .apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
            }.getOrNull()
        }
        // The wake lock times out after 12 h (and a lock can be dropped): take it again on
        // the next start rather than recording the rest of the way unprotected.
        wakeLock?.takeIf { !it.isHeld }?.let { runCatching { it.acquire(12 * 60 * 60 * 1000L) } }
        if (wifiLock == null) {
            wifiLock = runCatching {
                @Suppress("DEPRECATION")
                (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Nuvio:LiveTvRecording")
                    .apply { setReferenceCounted(false); acquire() }
            }.getOrNull()
        }
        wifiLock?.takeIf { !it.isHeld }?.let { runCatching { it.acquire() } }
        // Sticky: if the system kills this service mid-recording it is recreated (with a null
        // intent) and goes back to the foreground instead of staying dead.
        return START_STICKY
    }

    override fun onDestroy() {
        report("Recording service stopped")
        runCatching { application.unregisterActivityLifecycleCallbacks(activityLog) }
        running = false
        runCatching { unregisterReceiver(stateReceiver) }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
        super.onDestroy()
    }

    /** Logged to logcat and to the debug report, so a stopped recording can be traced to the service. */
    private fun report(line: String) {
        Log.i(TAG, line)
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add(line)
    }

    /** How often Android lets this app run in the background; a restricted app is stopped sooner. */
    private fun standbyBucket(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return "not available before Android 9"
        return runCatching {
            val bucket = getSystemService(android.app.usage.UsageStatsManager::class.java)?.appStandbyBucket
                ?: return "unknown"
            when (bucket) {
                5 -> "exempted"
                10 -> "active"
                20 -> "working set"
                30 -> "frequent"
                40 -> "rare"
                45 -> "restricted"
                50 -> "never"
                else -> "bucket $bucket"
            }
        }.getOrDefault("unknown")
    }

    private fun processUpSeconds(): Long = runCatching {
        (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) / 1000
    }.getOrDefault(-1L)

    /** Android 15+ limits how long a data-sync service may run in a day; logged if it's reached. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        report("Recording service reached its foreground time limit (type $fgsType)")
        super.onTimeout(startId, fgsType)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
