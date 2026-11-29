// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
//
// Permission is hereby granted, free of charge, to any person obtaining a
// copy of this software and associated documentation files (the "Software"),
// to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense,
// and/or sell copies of the Software, and to permit persons to whom the
// Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package com.example.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class HexExchangeEntry(
    val timestamp: String,
    val label: String,
    val txHex: String,
    val rxHex: String,
    val status: String
)

/**
 * Ported from `HelperClasses/LogFile.cs` (`WPinternals.HelperClasses.LogFile`)
 * Writes timestamped log lines (`yyyy-MM-dd HH:mm:ss.fff: <message>`) to both an in-memory StateFlow
 * and a persistent file in `context.filesDir/logs/` that can be shared via Android's Share sheet.
 */
object AppLogger {

    private val lock = Any()
    private var logFile: File? = null

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    private val _hexExchanges = MutableStateFlow<List<HexExchangeEntry>>(emptyList())
    val hexExchanges: StateFlow<List<HexExchangeEntry>> = _hexExchanges.asStateFlow()

    /**
     * Initializes the timestamped log file in `filesDir/logs/`.
     * Original C#: `LogFile.LogFile()` static constructor & `LogFile.LogApplicationVersion()`
     */
    fun init(context: Context) {
        synchronized(lock) {
            if (logFile != null) return
            val logsDir = File(context.filesDir, "logs")
            if (!logsDir.exists()) {
                logsDir.mkdirs()
            }
            val fileStamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val file = File(logsDir, "LumiaFFUFlasher_$fileStamp.log")
            logFile = file
            log("Lumia FFU Flasher v1.0 (Android USB OTG Port of WPinternals)")
            log("Original WPinternals Copyright (c) 2018 Rene Lergner - @Heathcliff74xda (MIT License)")
        }
    }

    /**
     * Original C#: `LogFile.Log(string logMessage, LogType Type)` in `HelperClasses/LogFile.cs`
     */
    fun log(message: String) {
        synchronized(lock) {
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "$timestamp: $message"
            val updated = (_logLines.value + line).takeLast(1500)
            _logLines.value = updated

            try {
                logFile?.let { file ->
                    FileWriter(file, true).use { writer ->
                        writer.appendLine(line)
                        writer.flush()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Records a raw USB TX/RX packet exchange for the PROBE and FLASH hex log inspector.
     */
    fun logHexExchange(label: String, txHex: String, rxHex: String, status: String = "OK") {
        synchronized(lock) {
            val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val entry = HexExchangeEntry(
                timestamp = timestamp,
                label = label,
                txHex = txHex,
                rxHex = rxHex,
                status = status
            )
            _hexExchanges.value = (_hexExchanges.value + entry).takeLast(500)
            log("[$label] TX: $txHex | RX: $rxHex ($status)")
        }
    }

    /**
     * Original C#: `LogFile.LogException(Exception Ex, LogType Type, string AdditionalInfo)` in `HelperClasses/LogFile.cs`
     */
    fun logException(ex: Throwable, additionalInfo: String? = null) {
        val infoSuffix = if (additionalInfo != null) " - $additionalInfo" else ""
        log("Error: ${ex.message ?: ex.javaClass.simpleName}$infoSuffix")
    }

    fun clearLogs() {
        synchronized(lock) {
            _logLines.value = emptyList()
            _hexExchanges.value = emptyList()
            log("Logs cleared by user.")
        }
    }

    fun getCurrentLogFile(): File? = logFile

    /**
     * Creates an `ACTION_SEND` chooser Intent to share the timestamped `.log` file.
     */
    fun createShareLogIntent(context: Context): Intent? {
        val file = logFile ?: return null
        if (!file.exists()) return null
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Lumia FFU Flasher Log (${file.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Share Lumia FFU Flasher Log")
    }
}
