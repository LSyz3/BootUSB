package com.example.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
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
import androidx.compose.material3.OutlinedButton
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
import com.example.data.model.VentoyState
import com.example.iso.VentoyInstaller
import com.example.ui.theme.LocalSemanticColors
import com.example.util.Formatters

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VentoyInstallCard(
    ventoyState: VentoyState,
    usbDevices: List<DetectedUsbDevice>,
    selectedDeviceId: Int?,
    isOtherBusy: Boolean,
    onRefreshDevices: () -> Unit,
    onSelectTargetDevice: (Int) -> Unit,
    onRequestPermission: (Int) -> Unit,
    onZipPicked: (android.net.Uri) -> Unit,
    onRequestInstallFromDownload: (Int) -> Unit,
    onRequestInstallFromZip: (Int) -> Unit,
    onCancelInstall: () -> Unit,
    modifier: Modifier = Modifier
) {
    val massStorageDevices = usbDevices.filter { it.isMassStorage }
    val selectedDevice = massStorageDevices.firstOrNull { it.deviceId == selectedDeviceId }
        ?: massStorageDevices.firstOrNull()
    val semantic = LocalSemanticColors.current

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onZipPicked(uri)
    }

    val alreadyVentoy = VentoyInstaller.isVentoyLayout(selectedDevice?.scsiInfo?.partitionTable)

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
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Layers,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Ventoy Multiboot Kurulumu",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Tek USB'de birden fazla Windows ve Linux ISO önyükleyin",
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

            // Layout summary pills
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StatusPill(
                    text = "MBR (UEFI + BIOS)",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
                StatusPill(
                    text = "exFAT Veri Bölümü",
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface
                )
                StatusPill(
                    text = "32 MB VTOYEFI",
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface
                )
                if (alreadyVentoy) {
                    StatusPill(
                        text = "Ventoy Algılandı ✓",
                        containerColor = semantic.successContainer,
                        contentColor = semantic.success,
                        icon = Icons.Rounded.CheckCircle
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
                        text = "Ventoy kurmak için OTG kablosuyla bir USB bellek bağlayın. Kurulum sonrası ISO dosyalarını doğrudan 'Ventoy' bölümüne kopyalayabilirsiniz.",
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
                                enabled = !ventoyState.isRunning,
                                label = {
                                    Text(
                                        text = dev.displayTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("ventoy_device_chip_${dev.deviceId}")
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
                                containerColor = if (selectedDevice.hasPermission) semantic.successContainer else semantic.warningContainer,
                                contentColor = if (selectedDevice.hasPermission) semantic.success else semantic.warning
                            )
                        }
                    }
                }

                // Selected offline ZIP info
                if (ventoyState.selectedZipName != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = ventoyState.selectedZipName,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // Progress / console / feedback
                if (ventoyState.isRunning) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LinearProgressIndicator(
                            progress = { ventoyState.progress.coerceIn(0f, 1f) },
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
                                text = ventoyState.statusMessage.ifBlank { "Kurulum hazırlanıyor…" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${(ventoyState.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                } else if (ventoyState.errorMessage != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = ventoyState.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                } else if (ventoyState.installedVersion != null) {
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
                                text = "Ventoy ${ventoyState.installedVersion} kuruldu! ISO dosyalarını USB'deki 'Ventoy' bölümüne kopyalayabilirsiniz.",
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.success
                            )
                        }
                    }
                }

                if (ventoyState.logLines.isNotEmpty()) {
                    ConsoleLogBox(logLines = ventoyState.logLines)
                }

                val target = selectedDevice
                if (target != null && !target.hasPermission) {
                    Button(
                        onClick = { onRequestPermission(target.deviceId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("ventoy_grant_permission_button"),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("USB Erişim İzni Ver")
                    }
                } else if (target != null) {
                    if (ventoyState.isRunning) {
                        OutlinedButton(
                            onClick = onCancelInstall,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("ventoy_cancel_button"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Kurulumu İptal Et")
                        }
                    } else {
                        Button(
                            onClick = { onRequestInstallFromDownload(target.deviceId) },
                            enabled = !isOtherBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("ventoy_install_download_button"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Resmi Ventoy İndir ve Kur")
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                                enabled = !isOtherBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("ventoy_pick_zip_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (ventoyState.selectedZipUri == null) "Yerel ZIP Seç" else "ZIP Değiştir",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (ventoyState.selectedZipUri != null) {
                                Button(
                                    onClick = { onRequestInstallFromZip(target.deviceId) },
                                    enabled = !isOtherBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.secondary,
                                        contentColor = MaterialTheme.colorScheme.onSecondary
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("ventoy_install_zip_button"),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    if (ventoyState.isRunning) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Text("ZIP'ten Kur", maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ConfirmVentoyDialog(
    ventoyState: VentoyState,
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
        title = { Text("Ventoy Kurulsun mu?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "UYARI: Hedef USB bellekteki TÜM veriler kalıcı olarak silinecek ve Ventoy MBR multiboot düzeni kurulacaktır:",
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
                        KeyValueRow("Düzen", "MBR (UEFI + BIOS)")
                        KeyValueRow("Bölüm 1", "exFAT • Ventoy")
                        KeyValueRow("Bölüm 2", "32 MB • VTOYEFI")
                        KeyValueRow(
                            "Kaynak",
                            if (ventoyState.pendingDownload) "GitHub Resmi Sürüm"
                            else ventoyState.selectedZipName ?: "Yerel ZIP"
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("confirm_ventoy_button")
            ) {
                Text("Ventoy Kur")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Vazgeç")
            }
        }
    )
}
