package com.example.ui

import android.app.Application
import com.example.mtp.MtpDuScanner
import com.example.mtp.MtpScanSummary
import com.example.usb.AndroidUsbTransport
import com.example.util.AppLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CabProbeUiState(
    val isScanning: Boolean = false,
    val logLines: List<String> = emptyList(),
    val lastSummary: MtpScanSummary? = null
) {
    val fullLogText: String
        get() = logLines.joinToString(separator = "\n")
}

/**
 * State holder for the "CAB Updater (Probe)" screen, owned by [FlasherViewModel].
 * Executes strictly read-only MTP 1.1 Device Service scans via [MtpDuScanner].
 */
class CabProbeStateHolder(
    private val application: Application,
    private val scope: CoroutineScope,
    private val usbTransport: AndroidUsbTransport
) {
    private val _uiState = MutableStateFlow(CabProbeUiState())
    val uiState: StateFlow<CabProbeUiState> = _uiState.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val scanner = MtpDuScanner(
        context = application.applicationContext,
        requestUsbPermission = { device ->
            usbTransport.requestPermission(device.deviceName)
        }
    )

    fun scanLumiaMtpServices(preferredDeviceName: String? = null) {
        if (_uiState.value.isScanning) return

        _uiState.value = CabProbeUiState(
            isScanning = true,
            logLines = listOf("[${nowStamp()}] Starting read-only MTP 1.1 Device Service scan..."),
            lastSummary = null
        )

        scope.launch {
            val summary = withContext(Dispatchers.IO) {
                usbTransport.operationMutex.withLock {
                    usbTransport.refreshDevices()
                    scanner.scanLumiaMtpServices(preferredDeviceName = preferredDeviceName) { rawMessage ->
                        appendLogBlock(rawMessage)
                    }
                }
            }
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                lastSummary = summary
            )
        }
    }

    fun clearLog() {
        if (_uiState.value.isScanning) return
        _uiState.value = CabProbeUiState()
    }

    private fun appendLogBlock(message: String) {
        val stamp = nowStamp()
        val splitLines = message.split('\n')
        val formatted = if (splitLines.size == 1 && message.isEmpty()) {
            listOf("")
        } else {
            splitLines.mapIndexed { idx, line ->
                if (idx == 0) "[$stamp] $line" else "               $line"
            }
        }
        AppLogger.log("[MTP-CAB-PROBE] $message")
        synchronized(this) {
            val updated = _uiState.value.logLines + formatted
            _uiState.value = _uiState.value.copy(logLines = updated)
        }
    }

    private fun nowStamp(): String = synchronized(timeFormat) { timeFormat.format(Date()) }
}
