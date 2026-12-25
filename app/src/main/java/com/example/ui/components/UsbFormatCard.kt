package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.DetectedUsbDevice
import com.example.data.model.FormatClusterSize
import com.example.data.model.UsbFormatType
import com.example.ui.MainUiState
import com.example.ui.theme.LocalSemanticColors
import com.example.util.Formatters

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbFormatCard(
    uiState: MainUiState,
    usbDevices: List<DetectedUsbDevice>,
    onRefreshDevices: () -> Unit,
    onSelectTargetDevice: (Int) -> Unit,
    onFormatTypeChanged: (UsbFormatType) -> Unit,
    onFormatLabelChanged: (String) -> Unit,
    onFormatClusterSizeChanged: (FormatClusterSize) -> Unit,
    onRequestPermission: (Int) -> Unit,
    onRequestFormat: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val massStorageDevices = usbDevices.filter { it.isMassStorage }
    val selectedDevice = massStorageDevices.firstOrNull { it.deviceId == uiState.formatTargetDeviceId }
        ?: massStorageDevices.firstOrNull()
    val semantic = LocalSemanticColors.current

    val availableClusters = when (uiState.formatType) {
        UsbFormatType.FAT32 -> FormatClusterSize.entries.filter {
            it == FormatClusterSize.AUTO || it == FormatClusterSize.KB_16 || it == FormatClusterSize.KB_32
        }
        UsbFormatType.NTFS -> FormatClusterSize.entries.filter {
            it != FormatClusterSize.KB_128
        }
        else -> FormatClusterSize.entries.filter {
            it != FormatClusterSize.KB_4 && it != FormatClusterSize.KB_8
        }
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.errorContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CleaningServices,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "USB Biçimlendirme (Format)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "FAT32, exFAT, NTFS veya ham sıfırlama (MBR)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRefreshDevices) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.cd_refresh_devices),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            if (massStorageDevices.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Biçimlendirmek için OTG kablosuyla bir USB bellek bağlayın. Bağlı depolama birimleri burada otomatik listelenir.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                if (massStorageDevices.size > 1) {
                    Text(
                        text = "HEDEF USB BELLEK",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        massStorageDevices.forEach { dev ->
                            FilterChip(
                                selected = dev.deviceId == selectedDevice?.deviceId,
                                onClick = { onSelectTargetDevice(dev.deviceId) },
                                enabled = !uiState.isFormatting,
                                label = {
                                    Text(
                                        text = dev.displayTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("format_device_chip_${dev.deviceId}")
                            )
                        }
                    }
                } else if (selectedDevice != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = selectedDevice.displayTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val capText = selectedDevice.scsiInfo?.capacityBytes
                                    ?.let { " • ${Formatters.formatBytes(it)}" } ?: ""
                                Text(
                                    text = "VID:PID ${selectedDevice.vidPidHex}$capText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            StatusPill(
                                text = if (selectedDevice.hasPermission) "Hazır" else "İzin Gerekli",
                                containerColor = if (selectedDevice.hasPermission) {
                                    semantic.successContainer
                                } else {
                                    semantic.warningContainer
                                },
                                contentColor = if (selectedDevice.hasPermission) {
                                    semantic.success
                                } else {
                                    semantic.warning
                                }
                            )
                        }
                    }
                }

                Text(
                    text = "DOSYA SİSTEMİ",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    UsbFormatType.entries.forEach { type ->
                        FilterChip(
                            selected = uiState.formatType == type,
                            onClick = { onFormatTypeChanged(type) },
                            enabled = !uiState.isFormatting,
                            label = { Text(type.label) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("format_type_${type.name.lowercase()}")
                        )
                    }
                }
                Text(
                    text = uiState.formatType.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Volume Label and Cluster Size (hidden for WIPE_RAW). Partition scheme is always MBR.
                if (uiState.formatType != UsbFormatType.WIPE_RAW) {
                    val maxLabelChars = if (uiState.formatType == UsbFormatType.NTFS) 32 else 11
                    OutlinedTextField(
                        value = uiState.formatLabel,
                        onValueChange = onFormatLabelChanged,
                        enabled = !uiState.isFormatting,
                        label = { Text("Birim Etiketi (Maks. $maxLabelChars karakter)") },
                        placeholder = { Text("BOOTUSB") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("format_label_input")
                    )

                    Text(
                        text = "KÜME BOYUTU (AYIRMA BİRİMİ)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        availableClusters.forEach { cluster ->
                            FilterChip(
                                selected = uiState.formatClusterSize == cluster,
                                onClick = { onFormatClusterSizeChanged(cluster) },
                                enabled = !uiState.isFormatting,
                                label = { Text(cluster.label) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("format_cluster_${cluster.name.lowercase()}")
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Biçimlendirme otomatik olarak MBR bölüm düzeniyle yapılır. Windows ve çoklu ISO kurulumu için yukarıdaki Ventoy aracını kullanabilirsiniz.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                if (uiState.isFormatting) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { uiState.formatProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = uiState.formatStatusMessage.ifBlank { "Biçimlendiriliyor…" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${(uiState.formatProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                } else if (uiState.formatError != null) {
                    Text(
                        text = uiState.formatError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (uiState.formatStatusMessage.startsWith("Tamamlandı:")) {
                    Surface(
                        color = semantic.successContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = semantic.success,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = uiState.formatStatusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.success
                            )
                        }
                    }
                }

                val target = selectedDevice
                if (target != null && !target.hasPermission) {
                    Button(
                        onClick = { onRequestPermission(target.deviceId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("format_grant_permission_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("USB Erişim İzni Ver")
                    }
                } else if (target != null) {
                    Button(
                        onClick = { onRequestFormat(target.deviceId) },
                        enabled = !uiState.isFormatting && !uiState.writeState.isActive && !uiState.ventoyState.isRunning,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("format_usb_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (uiState.isFormatting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onError
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Biçimlendiriliyor…")
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.CleaningServices,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (uiState.formatType == UsbFormatType.WIPE_RAW) {
                                    "USB Belleği Sıfırla (RAW)"
                                } else {
                                    "${uiState.formatType.label} Olarak Biçimlendir (MBR)"
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ConfirmFormatDialog(
    uiState: MainUiState,
    targetDevice: DetectedUsbDevice?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text("USB Biçimlendirilsin mi?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Aşağıdaki USB bellekteki TÜM veriler kalıcı olarak silinecektir:",
                    style = MaterialTheme.typography.bodySmall
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        KeyValueRow("Aygıt", targetDevice?.displayTitle ?: "USB Bellek")
                        if (targetDevice != null) {
                            KeyValueRow("VID:PID", targetDevice.vidPidHex, monospaceValue = true)
                            targetDevice.scsiInfo?.capacityBytes?.let {
                                KeyValueRow("Kapasite", Formatters.formatBytes(it), monospaceValue = true)
                            }
                        }
                        KeyValueRow("Biçim", uiState.formatType.label)
                        if (uiState.formatType != UsbFormatType.WIPE_RAW) {
                            KeyValueRow("Düzen", "MBR")
                            KeyValueRow("Etiket", uiState.formatLabel.ifBlank { "BOOTUSB" }, monospaceValue = true)
                            KeyValueRow("Küme", uiState.formatClusterSize.label)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("confirm_format_button")
            ) {
                Text("Biçimlendir")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Vazgeç")
            }
        }
    )
}
