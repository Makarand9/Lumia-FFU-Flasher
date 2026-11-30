package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LumiaBorder
import com.example.ui.theme.LumiaCyan
import com.example.ui.theme.LumiaDeepBg
import com.example.ui.theme.LumiaSurface
import com.example.ui.theme.LumiaSurfaceElevated
import com.example.ui.theme.TelemetryGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import kotlinx.coroutines.delay

/**
 * Shared live-scrolling monospace log card with a "Copy Log" clipboard button
 * used across every screen in Lumia FFU Flasher.
 */
@Composable
fun LiveMonospaceLogCard(
    title: String,
    logLines: List<String>,
    placeholderText: String = "No log output yet.",
    clipboardLabel: String = "Lumia FFU Flasher Log",
    onClear: (() -> Unit)? = null,
    logBoxHeight: Dp = 200.dp,
    testTagPrefix: String = "live_log",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var copiedNotice by remember { mutableStateOf(false) }
    val verticalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()

    val fullText = remember(logLines) { logLines.joinToString("\n") }

    LaunchedEffect(logLines.size) {
        if (logLines.isNotEmpty()) {
            verticalScroll.scrollTo(verticalScroll.maxValue)
        }
    }

    LaunchedEffect(copiedNotice) {
        if (copiedNotice) {
            delay(2200L)
            copiedNotice = false
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = LumiaSurface),
        border = BorderStroke(1.dp, LumiaBorder),
        modifier = modifier
            .fillMaxWidth()
            .testTag("${testTagPrefix}_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$title (${logLines.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = LumiaCyan,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            if (fullText.isNotEmpty()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText(clipboardLabel, fullText))
                                copiedNotice = true
                            }
                        },
                        enabled = logLines.isNotEmpty(),
                        modifier = Modifier.testTag("${testTagPrefix}_copy_button")
                    ) {
                        Icon(
                            imageVector = if (copiedNotice) Icons.Default.CheckCircle else Icons.Default.ContentCopy,
                            contentDescription = "Copy Log",
                            tint = if (copiedNotice) TelemetryGreen else LumiaCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (copiedNotice) "Copied" else "Copy Log",
                            color = if (copiedNotice) TelemetryGreen else TextPrimary
                        )
                    }
                    if (onClear != null) {
                        OutlinedButton(
                            onClick = onClear,
                            enabled = logLines.isNotEmpty(),
                            modifier = Modifier.testTag("${testTagPrefix}_clear_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Clear Log",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Surface(
                color = LumiaDeepBg,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, LumiaBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(logBoxHeight)
                    .testTag("${testTagPrefix}_scroll_box")
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(LumiaSurfaceElevated)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "LIVE MONOSPACE LOG",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = LumiaCyan
                        )
                        Text(
                            text = "${logLines.size} lines",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = TextMuted
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp)
                    ) {
                        if (logLines.isEmpty()) {
                            Text(
                                text = placeholderText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = TextMuted
                            )
                        } else {
                            SelectionContainer {
                                Text(
                                    text = fullText,
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = TextPrimary,
                                    softWrap = false,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(verticalScroll)
                                        .horizontalScroll(horizontalScroll)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
