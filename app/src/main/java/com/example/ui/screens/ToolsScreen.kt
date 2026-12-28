package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.DetectedUsbDevice
import com.example.data.model.ExternalStorageVolume
import com.example.data.model.FormatClusterSize
import com.example.data.model.UsbFormatType
import com.example.ui.MainUiState
import com.example.ui.components.ConfirmFormatDialog
import com.example.ui.components.ConfirmVentoyDialog
import com.example.ui.components.KeyValueRow
import com.example.ui.components.Sha256CheckCard
import com.example.ui.components.StatusPill
import com.example.ui.components.StorageVolumeCard
import com.example.ui.components.UsbFormatCard
import com.example.ui.components.VentoyInstallCard
import com.example.util.Formatters

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolsScreen(
    uiState: MainUiState,
    usbDevices: List<DetectedUsbDevice>,
    storageVolumes: List<ExternalStorageVolume>,
    onRefreshDevices: () -> Unit,
    onRequestPermission: (Int) -> Unit,
    onProbeDevice: (Int) -> Unit,
    onSelectFormatDevice: (Int) -> Unit,
    onFormatTypeChanged: (UsbFormatType) -> Unit,
    onFormatLabelChanged: (String) -> Unit,
    onFormatClusterSizeChanged: (FormatClusterSize) -> Unit,
    onRequestFormat: (Int) -> Unit,
    onConfirmFormat: () -> Unit,
    onDismissFormat: () -> Unit,
    onSelectVentoyDevice: (Int) -> Unit,
    onVentoyZipPicked: (android.net.Uri) -> Unit,
    onRequestVentoyDownload: (Int) -> Unit,
    onRequestVentoyZip: (Int) -> Unit,
    onConfirmVentoy: () -> Unit,
    onDismissVentoy: () -> Unit,
    onCancelVentoy: () -> Unit,
    onSha256FilePicked: (android.net.Uri) -> Unit,
    onRecomputeSha256: () -> Unit,
    onCancelSha256: () -> Unit,
    onExpectedSha256Changed: (String) -> Unit,
    onCopiedSha256Message: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column {
                    Text(
                        text = "Araçlar",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Ventoy multiboot, MBR USB biçimlendirme, SHA-256 kontrol ve bölüm okuyucu",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Tool 1: Ventoy Multiboot Installer
            item {
                VentoyInstallCard(
                    ventoyState = uiState.ventoyState,
                    usbDevices = usbDevices,
                    selectedDeviceId = uiState.ventoyTargetDeviceId,
                    isOtherBusy = uiState.isFormatting || uiState.writeState.isActive,
                    onRefreshDevices = onRefreshDevices,
                    onSelectTargetDevice = onSelectVentoyDevice,
                    onRequestPermission = onRequestPermission,
                    onZipPicked = onVentoyZipPicked,
                    onRequestInstallFromDownload = onRequestVentoyDownload,
                    onRequestInstallFromZip = onRequestVentoyZip,
                    onCancelInstall = onCancelVentoy
                )
            }

            // Tool 2: USB Formatter (always MBR)
            item {
                UsbFormatCard(
                    uiState = uiState,
                    usbDevices = usbDevices,
                    onRefreshDevices = onRefreshDevices,
                    onSelectTargetDevice = onSelectFormatDevice,
                    onFormatTypeChanged = onFormatTypeChanged,
                    onFormatLabelChanged = onFormatLabelChanged,
                    onFormatClusterSizeChanged = onFormatClusterSizeChanged,
                    onRequestPermission = onRequestPermission,
                    onRequestFormat = onRequestFormat
                )
            }

            // Tool 3: SHA-256 Hash Check
            item {
                Sha256CheckCard(
                    state = uiState.sha256State,
                    onFilePicked = onSha256FilePicked,
                    onRecompute = onRecomputeSha256,
                    onCancel = onCancelSha256,
                    onExpectedHashChanged = onExpectedSha256Changed,
                    onCopiedMessage = onCopiedSha256Message
                )
            }

            // Tool 4: Connected OTG USB Partition Table Inspector
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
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
                                    Icons.Rounded.Usb,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Bağlı USB Disk ve Bölüm Tablosu",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "SCSI kimliği ve LBA 0/1 MBR-GPT bölüm tablosu analizi",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = onRefreshDevices) {
                                Icon(
                                    Icons.Rounded.Refresh,
                                    contentDescription = stringResource(R.string.cd_refresh_devices),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (usbDevices.isEmpty()) {
                            Text(
                                text = "Şu anda OTG üzerinden bağlı bir USB Host aygıtı algılanmadı. Bir USB bellek taktığınızda burada otomatik görünecektir.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            usbDevices.forEach { device ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = device.displayTitle,
                                                    style = MaterialTheme.typography.titleSmall
                                                )
                                                Text(
                                                    text = "${device.deviceName} • VID:PID ${device.vidPidHex}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            StatusPill(
                                                text = if (device.isMassStorage) "MSC" else "Sınıf ${device.usbClass}",
                                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        }

                                        val scsi = device.scsiInfo
                                        if (scsi != null) {
                                            KeyValueRow("Üretici / Ürün", "${scsi.vendor} ${scsi.product}".trim(), monospaceValue = true)
                                            KeyValueRow("Revizyon", scsi.revision.ifBlank { "—" }, monospaceValue = true)
                                            KeyValueRow("Toplam Kapasite", Formatters.formatBytes(scsi.capacityBytes), monospaceValue = true)
                                            KeyValueRow("Blok Sayısı", "${scsi.blockCount} × ${scsi.blockSizeBytes}B", monospaceValue = true)

                                            val pt = scsi.partitionTable
                                            if (pt != null) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                                    shape = RoundedCornerShape(10.dp),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Column(modifier = Modifier.padding(10.dp)) {
                                                        Text(
                                                            text = "Bölüm Düzeni: ${pt.scheme}",
                                                            style = MaterialTheme.typography.titleSmall,
                                                            color = MaterialTheme.colorScheme.primary
                                                        )
                                                        Text(
                                                            text = pt.rawDescription,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                        if (pt.entries.isNotEmpty()) {
                                                            Spacer(modifier = Modifier.height(6.dp))
                                                            pt.entries.forEach { entry ->
                                                                KeyValueRow(
                                                                    label = "#${entry.index} ${entry.typeLabel}${if (entry.bootable) " ★" else ""}",
                                                                    value = Formatters.formatBytes(entry.sizeBytes),
                                                                    monospaceValue = true
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        if (device.isMassStorage) {
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                if (!device.hasPermission) {
                                                    FilledTonalButton(
                                                        onClick = { onRequestPermission(device.deviceId) },
                                                        modifier = Modifier.heightIn(min = 48.dp)
                                                    ) {
                                                        Text("İzin Ver")
                                                    }
                                                } else {
                                                    FilledTonalButton(
                                                        onClick = { onProbeDevice(device.deviceId) },
                                                        enabled = !device.isProbing && !uiState.isFormatting && !uiState.ventoyState.isRunning,
                                                        modifier = Modifier.heightIn(min = 48.dp)
                                                    ) {
                                                        if (device.isProbing) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(16.dp),
                                                                strokeWidth = 2.dp
                                                            )
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                        }
                                                        Text("Bölümleri Oku")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        val removableVolumes = storageVolumes.filter { it.isRemovable }
                        if (removableVolumes.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "HARİCİ SÜRÜCÜLER (${removableVolumes.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            removableVolumes.forEach { vol ->
                                StorageVolumeCard(volume = vol)
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.showConfirmFormatDialog) {
        val target = usbDevices.firstOrNull { it.deviceId == uiState.formatTargetDeviceId }
        ConfirmFormatDialog(
            uiState = uiState,
            targetDevice = target,
            onConfirm = onConfirmFormat,
            onDismiss = onDismissFormat
        )
    }

    if (uiState.ventoyState.showConfirmDialog) {
        val target = usbDevices.firstOrNull { it.deviceId == uiState.ventoyTargetDeviceId }
        ConfirmVentoyDialog(
            ventoyState = uiState.ventoyState,
            targetDevice = target,
            onConfirm = onConfirmVentoy,
            onDismiss = onDismissVentoy
        )
    }
}
