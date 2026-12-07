package com.yoopen.player.presentation.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yoopen.player.data.logging.LogCategory
import com.yoopen.player.data.logging.PlayerLogBuffer
import com.yoopen.player.data.usb.UsbDirectDacManager
import kotlinx.coroutines.delay
import java.util.Locale

private val AuditMint = Color(0xFF81C784)
private val AuditBrightGreen = Color(0xFF69F0AE)
private val AuditAmber = Color(0xFFFFD54F)
private val AuditErrorRed = Color(0xFFFF6E6E)

/**
 * Audiophile USB DAC System Logs & Hardware Audit Sheet (tsrossa-inspired M3 Expressive design).
 * Triggered by tapping the DAC status pill in the top bar or sidebar drawer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DacDiagnosticsSheet(
    usbDacManager: UsbDirectDacManager,
    logBuffer: PlayerLogBuffer,
    currentTrackLabel: String? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val diag by usbDacManager.diagnostics.collectAsStateWithLifecycle()
    val allLogs by logBuffer.logsFlow.collectAsStateWithLifecycle()
    var showGainSheet by remember { mutableStateOf(false) }

    // Live telemetry polling while sheet is visible
    LaunchedEffect(Unit) {
        while (true) {
            usbDacManager.refreshDiagnostics()
            delay(800)
        }
    }

    val dacLogs = remember(allLogs) {
        allLogs.filter {
            it.category == LogCategory.DAC ||
                it.category == LogCategory.AUDIO ||
                it.category == LogCategory.ERROR
        }.take(40)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                !diag.isConnected -> MaterialTheme.colorScheme.outline
                                diag.isBitPerfect -> AuditBrightGreen
                                else -> AuditAmber
                            }
                        )
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Диагностика и логи ЦАП",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Bit-Perfect ${diag.uacVersion} • аппаратный аудит",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Primary Report Action Pills (Copy Report / Share Report)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        val report = usbDacManager.buildDiagnosticsReport(dacLogs, currentTrackLabel)
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("YoPlayer DAC Report", report))
                        Toast.makeText(context, "Отчёт ЦАП скопирован", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = AuditMint
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Копировать",
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                FilledTonalButton(
                    onClick = {
                        val report = usbDacManager.buildDiagnosticsReport(dacLogs, currentTrackLabel)
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "YoPlayer USB DAC Diagnostics")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(sendIntent, "Поделиться отчётом ЦАП"))
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = AuditMint
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Поделиться",
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Quick Hardware Actions: Gain Control & Reconnect
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = { showGainSheet = true },
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = RoundedCornerShape(21.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Громкость ${diag.volumePercent}%",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }

                FilledTonalButton(
                    onClick = {
                        usbDacManager.reconnectDac()
                        Toast.makeText(context, "Переподключение USB ЦАП...", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = RoundedCornerShape(21.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Переподключить",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            // SECTION 1: DEVICE & HARDWARE
            AuditSectionHeader(title = "УСТРОЙСТВО И ОБОРУДОВАНИЕ")
            Spacer(modifier = Modifier.height(10.dp))

            AuditRow(label = "Модель ЦАП", value = diag.deviceName)
            if (diag.vendorId != 0 || diag.productId != 0) {
                AuditRow(
                    label = "USB VID:PID",
                    value = String.format(Locale.US, "%04X:%04X", diag.vendorId, diag.productId)
                )
            }
            AuditRow(
                label = "Статус USB",
                value = if (diag.isExclusiveActive) "ACTIVE (Exclusive)" else "IDLE",
                valueColor = if (diag.isExclusiveActive) AuditMint else MaterialTheme.colorScheme.onSurfaceVariant
            )
            AuditRow(label = "Драйвер", value = diag.driverEngine)
            AuditRow(label = "Протокол UAC", value = diag.uacVersion)
            AuditRow(label = "Шина USB", value = diag.usbBusSpeed)
            AuditRow(
                label = "Интерфейсы",
                value = if (diag.claimedInterfaces.isNotEmpty()) {
                    "${diag.claimedInterfaces.joinToString(", ")} (Alt ${diag.activeAltSetting})"
                } else "—"
            )
            if (diag.endpointAddress != 0) {
                AuditRow(
                    label = "Endpoint / Пакет",
                    value = String.format(
                        Locale.US,
                        "0x%02X • %dB • %s",
                        diag.endpointAddress,
                        diag.maxPacketSize,
                        diag.syncType
                    )
                )
            }

            // Supported Rates multiline row (matches tsrossa layout)
            if (diag.supportedRates.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Поддерживаемые частоты",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = diag.supportedRates.joinToString(", ") { formatRateShort(it) },
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            AuditRow(
                label = "Поддерживаемая битность",
                value = if (diag.supportedBitDepths.isNotEmpty()) {
                    diag.supportedBitDepths.joinToString(" / ") + " bit"
                } else "—"
            )

            Spacer(modifier = Modifier.height(18.dp))

            // SECTION 2: SIGNAL PATH
            AuditSectionHeader(title = "АУДИОТРАКТ (SIGNAL PATH)")
            Spacer(modifier = Modifier.height(10.dp))

            AuditRow(
                label = "Состояние потока",
                value = if (diag.isStreaming) "PLAYING" else "IDLE",
                valueColor = if (diag.isStreaming) AuditBrightGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )
            AuditRow(
                label = "Входной поток",
                value = if (diag.inputSampleRate > 0) {
                    "${diag.inputBitDepth}-Bit / ${formatRateKhz(diag.inputSampleRate)}"
                } else "—"
            )
            AuditRow(
                label = "Выход на ЦАП",
                value = if (diag.outputSampleRate > 0) {
                    "${diag.outputBitDepth}-Bit / ${formatRateKhz(diag.outputSampleRate)}"
                } else "—"
            )
            AuditRow(
                label = "Передача",
                value = when {
                    !diag.isConnected -> "[ ОТКЛЮЧЁН ]"
                    diag.isBitPerfect -> "[ ✓ BIT-PERFECT ]"
                    else -> "[ ↻ ADAPTED / DSP ]"
                },
                valueColor = when {
                    !diag.isConnected -> MaterialTheme.colorScheme.onSurfaceVariant
                    diag.isBitPerfect -> AuditBrightGreen
                    else -> AuditAmber
                }
            )
            AuditRow(
                label = "Разрядность тракта",
                value = if (diag.isConnected) {
                    "[ ✓ NATIVE ${diag.outputBitDepth}-BIT ]"
                } else "—",
                valueColor = if (diag.isConnected) AuditBrightGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )
            AuditRow(
                label = "Аппаратный клок",
                value = formatRateKhz(diag.outputSampleRate)
            )
            AuditRow(
                label = "Громкость",
                value = String.format(
                    Locale.US,
                    "%d%% (%.1f dB) • %s",
                    diag.volumePercent,
                    diag.volumeDb,
                    if (diag.isHardwareVolumeActive) "HW UAC" else "64-bit DSP"
                ),
                valueColor = if (diag.isHardwareVolumeActive) AuditMint else MaterialTheme.colorScheme.onSurface
            )
            AuditRow(
                label = "Ошибки I/O / Underruns",
                value = "${diag.ioErrorCount} / ${diag.underrunCount}",
                valueColor = if (diag.ioErrorCount == 0L && diag.underrunCount == 0L) AuditMint else AuditErrorRed
            )

            Spacer(modifier = Modifier.height(18.dp))

            // SECTION 3: ENGINE CONFIGURATION
            AuditSectionHeader(title = "КОНФИГУРАЦИЯ ДВИЖКА")
            Spacer(modifier = Modifier.height(10.dp))

            val fillPct = if (diag.ringCapacityBytes > 0) {
                ((diag.ringAvailableBytes * 100L) / diag.ringCapacityBytes).toInt().coerceIn(0, 100)
            } else 0
            AuditRow(
                label = "Кольцевой буфер",
                value = "${diag.ringCapacityBytes / 1024} KB Lock-Free ($fillPct%)",
                valueColor = AuditMint
            )
            AuditRow(
                label = "Очередь ISO URB",
                value = "${diag.numUrbs} URBs × ${diag.isoPacketsPerUrb} pkts @ ${diag.microframeFps}Hz"
            )
            AuditRow(
                label = "Передано URB",
                value = String.format(Locale.US, "%,d", diag.totalSubmittedUrbs)
            )
            AuditRow(
                label = "Обработка PCM",
                value = "TPDF Dither • Soft-Ramp 4ms",
                valueColor = AuditMint
            )

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 4: LIVE DIAGNOSTIC LOGS
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                AuditSectionHeader(title = "ЖИВОЙ ЛОГ ЦАП (${dacLogs.size})", modifier = Modifier.weight(1f))
                IconButton(
                    onClick = { logBuffer.clear() },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Очистить логи",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF0C0E0D),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                        shape = RoundedCornerShape(16.dp)
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (dacLogs.isEmpty()) {
                        Text(
                            text = "Событий ЦАП пока нет — подключите USB DAC или запустите воспроизведение.",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = Color(0xFF8A948D)
                        )
                    } else {
                        dacLogs.take(18).forEach { entry ->
                            val tagColor = when (entry.category) {
                                LogCategory.DAC -> AuditBrightGreen
                                LogCategory.AUDIO -> AuditAmber
                                LogCategory.ERROR -> AuditErrorRed
                                else -> Color(0xFFA0ABA3)
                            }
                            Text(
                                text = "[${entry.timestamp}] ${entry.message}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.5.sp
                                ),
                                color = tagColor
                            )
                        }
                    }
                }
            }
        }
    }

    if (showGainSheet) {
        MasterOutputGainSheet(
            usbDacManager = usbDacManager,
            onDismiss = { showGainSheet = false }
        )
    }
}

@Composable
private fun AuditSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "— $title —",
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            ),
            color = AuditMint
        )
        Spacer(modifier = Modifier.width(10.dp))
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
        )
    }
}

@Composable
private fun AuditRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.46f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            ),
            color = valueColor,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.54f)
        )
    }
}

private fun formatRateShort(hz: Int): String {
    return if (hz % 1000 == 0) "${hz / 1000}k" else String.format(Locale.US, "%.1fk", hz / 1000.0)
}

private fun formatRateKhz(hz: Int): String {
    if (hz <= 0) return "—"
    return String.format(Locale.US, "%.1f kHz", hz / 1000.0)
}
