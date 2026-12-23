package com.example.antminerconnectiontest.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.antminerconnectiontest.MainActivity
import com.example.antminerconnectiontest.data.storage.MinerStorageManager
import com.example.antminerconnectiontest.domain.diagnosis.MinerDiagnosisCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service keeping the on-Wi-Fi miner diagnosis guard alive when the
 * app is backgrounded or swiped away. Mirrors [MinerRelayService]'s pattern,
 * including Android 15/16 `dataSync` [onTimeout] handling and safe API 31+ start.
 */
class MinerDiagnosisService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var storageManager: MinerStorageManager
    private lateinit var coordinator: MinerDiagnosisCoordinator
    private var guardJob: Job? = null

    private val notificationLock = Any()
    private var lastTitle: String? = null
    private var lastBody: String? = null

    companion object {
        const val CHANNEL_ID = "antminer_diagnosis_guard_channel"
        const val NOTIFICATION_ID = 1002
        const val POLL_INTERVAL_MS = 30_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, MinerDiagnosisService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Background start restrictions on Android 12+ must not crash the app.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MinerDiagnosisService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        storageManager = MinerStorageManager(applicationContext)
        coordinator = MinerDiagnosisCoordinator.getInstance(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Miner Guard Starting", "Checking saved miners on Wi-Fi...")
        )
        startGuardLoop()
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15/16 enforces a 6h/24h runtime cap on dataSync FGS.
        // Stop cleanly instead of crashing when the cap expires.
        isRunning = false
        guardJob?.cancel()
        stopSelf(startId)
    }

    private fun startGuardLoop() {
        if (guardJob?.isActive == true) return
        guardJob = serviceScope.launch {
            while (isActive) {
                try {
                    val profiles = storageManager.loadSavedProfiles()
                    val (title, body) = coordinator.pollAllSavedProfiles(
                        profiles = profiles,
                        isWifiConnected = isWifiConnected()
                    )
                    updateNotification(title, body)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort per cycle; keep the guard loop alive.
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun isWifiConnected(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Throwable) {
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Miner Diagnosis Guard",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors saved miners on Wi-Fi for overheating, fan, chip, pool, and restart issues"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, body: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(title: String, body: String) {
        synchronized(notificationLock) {
            if (title == lastTitle && body == lastBody) return
            lastTitle = title
            lastBody = body
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(title, body))
    }

    override fun onDestroy() {
        isRunning = false
        guardJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
