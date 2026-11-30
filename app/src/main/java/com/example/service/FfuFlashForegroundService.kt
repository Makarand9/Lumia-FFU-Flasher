package com.example.service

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.emergency.EmergencyDryRunTicket
import com.example.emergency.EmergencyFlashResult
import com.example.emergency.EmergencyOrchestrator
import com.example.protocol.DryRunTicket
import com.example.protocol.FlashExecutionResult
import com.example.protocol.LumiaFlashOrchestrator
import com.example.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real-time telemetry state exposed by [FfuFlashForegroundService] while flashing.
 */
data class FlashServiceTelemetry(
    val isFlashing: Boolean = false,
    val stageText: String = "Idle",
    val percentage: Int = 0,
    val bytesWritten: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbps: Double = 0.0,
    val etaSeconds: Long? = null,
    val retriesUsed: Int = 0,
    val lastResult: FlashExecutionResult? = null
)

/**
 * Real-time telemetry state exposed by [FfuFlashForegroundService] during Qualcomm 9008 Emergency Flash.
 */
data class EmergencyFlashServiceTelemetry(
    val isFlashing: Boolean = false,
    val stageText: String = "Idle",
    val percentage: Int = 0,
    val bytesWritten: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbps: Double = 0.0,
    val etaSeconds: Long? = null,
    val lastResult: EmergencyFlashResult? = null
)

/**
 * Android 14 (`connectedDevice` foregroundServiceType) Foreground Service with a Partial WakeLock,
 * live notification progress bar, and transfer speed telemetry.
 */
class FfuFlashForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var flashJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_FLASH -> {
                val ticket = pendingTicket
                val orchestrator = activeOrchestrator
                if (ticket == null || orchestrator == null) {
                    AppLogger.log("FfuFlashForegroundService started without active DryRunTicket or Orchestrator.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (flashJob?.isActive == true) {
                    AppLogger.log("Flash job is already running in ForegroundService.")
                    return START_NOT_STICKY
                }
                startForegroundWithType(buildNotification("Initializing Lumia FFU Flash...", 0, 0.0))
                runFlashInBackground(orchestrator, ticket)
            }

            ACTION_START_EMERGENCY_FLASH -> {
                val ticket = pendingEmergencyTicket
                val orchestrator = activeEmergencyOrchestrator
                if (ticket == null || orchestrator == null) {
                    AppLogger.log("FfuFlashForegroundService started without active EmergencyDryRunTicket or EmergencyOrchestrator.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (flashJob?.isActive == true) {
                    AppLogger.log("A flash job is already running in ForegroundService.")
                    return START_NOT_STICKY
                }
                startForegroundWithType(buildNotification("Initializing Emergency 9008 Flash...", 0, 0.0))
                runEmergencyFlashInBackground(orchestrator, ticket)
            }

            ACTION_CANCEL_FLASH -> {
                cancelRequested.set(true)
                AppLogger.log("User requested FFU flash cancellation (will stop cleanly between blocks).")
            }

            ACTION_STOP_SERVICE -> {
                releaseWakeLockSafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun runFlashInBackground(
        orchestrator: LumiaFlashOrchestrator,
        ticket: DryRunTicket
    ) {
        acquireWakeLock()
        _telemetry.value = FlashServiceTelemetry(
            isFlashing = true,
            stageText = "Acquiring wake lock & preparing USB pipeline...",
            percentage = 0,
            bytesWritten = 0L,
            totalBytes = ticket.ffuTotalSize,
            speedMbps = 0.0,
            etaSeconds = null,
            retriesUsed = 0,
            lastResult = null
        )

        cancelRequested.set(false)
        flashJob = serviceScope.launch {
            try {
                val result = orchestrator.executeFlash(
                    ticket = ticket,
                    isCancelled = { cancelRequested.get() }
                ) { stage, pct, written, total, speedMbps, etaSec, retries ->
                    _telemetry.value = FlashServiceTelemetry(
                        isFlashing = true,
                        stageText = stage,
                        percentage = pct,
                        bytesWritten = written,
                        totalBytes = total,
                        speedMbps = speedMbps,
                        etaSeconds = etaSec,
                        retriesUsed = retries,
                        lastResult = null
                    )
                    updateNotification(stage, pct, speedMbps)
                }

                val finalStage = if (result.succeeded) {
                    "Flash complete (${"%.2f".format(result.averageSpeedMbps)} MB/s)"
                } else {
                    "Flash stopped: ${result.errorMessage}"
                }

                _telemetry.value = _telemetry.value.copy(
                    isFlashing = false,
                    stageText = finalStage,
                    percentage = if (result.succeeded) 100 else _telemetry.value.percentage,
                    bytesWritten = result.bytesFlashed,
                    speedMbps = result.averageSpeedMbps,
                    retriesUsed = result.retriesUsed,
                    lastResult = result
                )
                updateNotification(finalStage, if (result.succeeded) 100 else _telemetry.value.percentage, result.averageSpeedMbps, ongoing = false)
            } finally {
                releaseWakeLockSafely()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
    }

    private fun runEmergencyFlashInBackground(
        orchestrator: EmergencyOrchestrator,
        ticket: EmergencyDryRunTicket
    ) {
        acquireWakeLock()
        _emergencyTelemetry.value = EmergencyFlashServiceTelemetry(
            isFlashing = true,
            stageText = "Acquiring wake lock & preparing Emergency 9008 pipeline...",
            percentage = 0,
            bytesWritten = 0L,
            totalBytes = ticket.totalTransferBytes,
            speedMbps = 0.0,
            etaSeconds = null,
            lastResult = null
        )

        flashJob = serviceScope.launch {
            try {
                val result = orchestrator.executeEmergencyFlash(ticket) { stage, pct, written, total, speedMbps, etaSec ->
                    _emergencyTelemetry.value = EmergencyFlashServiceTelemetry(
                        isFlashing = true,
                        stageText = stage,
                        percentage = pct,
                        bytesWritten = written,
                        totalBytes = total,
                        speedMbps = speedMbps,
                        etaSeconds = etaSec,
                        lastResult = null
                    )
                    updateNotification(stage, pct, speedMbps)
                }

                val finalStage = if (result.succeeded) {
                    "Emergency flash complete (${"%.2f".format(result.averageSpeedMbps)} MB/s)"
                } else {
                    "Emergency flash stopped: ${result.summaryMessage}"
                }

                _emergencyTelemetry.value = _emergencyTelemetry.value.copy(
                    isFlashing = false,
                    stageText = finalStage,
                    percentage = if (result.succeeded) 100 else _emergencyTelemetry.value.percentage,
                    bytesWritten = result.bytesWritten,
                    totalBytes = result.totalBytes,
                    speedMbps = result.averageSpeedMbps,
                    lastResult = result
                )
                updateNotification(
                    finalStage,
                    if (result.succeeded) 100 else _emergencyTelemetry.value.percentage,
                    result.averageSpeedMbps,
                    ongoing = false
                )
            } finally {
                releaseWakeLockSafely()
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LumiaFFUFlasher::UsbOtgFlashWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(45 * 60 * 1000L) // Max 45 minutes safety timeout
            }
            AppLogger.log("Acquired PARTIAL_WAKE_LOCK (LumiaFFUFlasher::UsbOtgFlashWakeLock)")
        } catch (e: Exception) {
            AppLogger.logException(e, "Failed to acquire WakeLock")
        }
    }

    private fun releaseWakeLockSafely() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    AppLogger.log("Released PARTIAL_WAKE_LOCK")
                }
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        stage: String,
        progressPct: Int,
        speedMbps: Double,
        ongoing: Boolean = true
    ): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = "$stage • $progressPct% • ${"%.2f".format(speedMbps)} MB/s"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setProgress(100, progressPct.coerceIn(0, 100), false)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun updateNotification(
        stage: String,
        progressPct: Int,
        speedMbps: Double,
        ongoing: Boolean = true
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(stage, progressPct, speedMbps, ongoing))
    }

    override fun onDestroy() {
        releaseWakeLockSafely()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "lumia_ffu_flash_channel"
        private const val NOTIFICATION_ID = 1020
        const val ACTION_START_FLASH = "com.example.service.action.START_FLASH"
        const val ACTION_START_EMERGENCY_FLASH = "com.example.service.action.START_EMERGENCY_FLASH"
        const val ACTION_CANCEL_FLASH = "com.example.service.action.CANCEL_FLASH"
        const val ACTION_STOP_SERVICE = "com.example.service.action.STOP_SERVICE"

        private val cancelRequested = AtomicBoolean(false)

        private val _telemetry = MutableStateFlow(FlashServiceTelemetry())
        val telemetry: StateFlow<FlashServiceTelemetry> = _telemetry.asStateFlow()

        private val _emergencyTelemetry = MutableStateFlow(EmergencyFlashServiceTelemetry())
        val emergencyTelemetry: StateFlow<EmergencyFlashServiceTelemetry> = _emergencyTelemetry.asStateFlow()

        @Volatile
        private var pendingTicket: DryRunTicket? = null

        @Volatile
        private var activeOrchestrator: LumiaFlashOrchestrator? = null

        @Volatile
        private var pendingEmergencyTicket: EmergencyDryRunTicket? = null

        @Volatile
        private var activeEmergencyOrchestrator: EmergencyOrchestrator? = null

        fun requestCancelFlash() {
            cancelRequested.set(true)
            AppLogger.log("Cancel requested for active FFU flash — stopping cleanly between blocks.")
        }

        fun startFlashService(
            context: Context,
            orchestrator: LumiaFlashOrchestrator,
            ticket: DryRunTicket
        ) {
            cancelRequested.set(false)
            pendingTicket = ticket
            activeOrchestrator = orchestrator
            val intent = Intent(context, FfuFlashForegroundService::class.java).apply {
                action = ACTION_START_FLASH
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startEmergencyFlashService(
            context: Context,
            orchestrator: EmergencyOrchestrator,
            ticket: EmergencyDryRunTicket
        ) {
            cancelRequested.set(false)
            pendingEmergencyTicket = ticket
            activeEmergencyOrchestrator = orchestrator
            val intent = Intent(context, FfuFlashForegroundService::class.java).apply {
                action = ACTION_START_EMERGENCY_FLASH
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
