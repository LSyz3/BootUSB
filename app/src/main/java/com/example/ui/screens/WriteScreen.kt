package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Eject
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.DetectedUsbDevice
import com.example.data.model.OperationPhase
import com.example.data.model.WriteMode
import com.example.data.model.WriteProgressState
import com.example.ui.MainUiState
import com.example.ui.components.ConsoleLogBox
import com.example.ui.components.KeyValueRow
import com.example.ui.components.PulsingLedDot
import com.example.ui.components.StatusPill
import com.example.ui.components.StepHeader
import com.example.ui.components.UsbDeviceCard
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalSemanticColors
import com.example.util.Formatters

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WriteScreen(
    uiState: MainUiState,
    usbDevices: List<DetectedUsbDevice>,
    onRefreshDevices: () -> Unit,
    onSelectUsbDevice: (Int) -> Unit,
    onRequestUsbPermission: (Int) -> Unit,
    onProbeUsbDevice: (Int) -> Unit,
    onIsoPicked: (android.net.Uri) -> Unit,
    onTargetFolderPicked: (android.net.Uri) -> Unit,
    onWriteModeChanged: (WriteMode) -> Unit,
    onOpenTools: () -> Unit,
    onStartClicked: () -> Unit,
    onConfirmStart: () -> Unit,
    onDismissConfirm: () -> Unit,
    onCancelActive: () -> Unit,
    onResetWriteState: () -> Unit,
    onEjectDisk: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onIsoPicked(uri)
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) onTargetFolderPicked(uri)
    }

    val semantic = LocalSemanticColors.current
    val selectedUsb = usbDevices.firstOrNull { it.deviceId == uiState.selectedUsbDeviceId }

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                LiveUsbHeroHeader(
                    usbCount = usbDevices.size,
                    hasMassStorage = usbDevices.any { it.isMassStorage },
                    onRefresh = onRefreshDevices
                )
            }

            item {
                AnimatedVisibility(
                    visible = uiState.writeState.phase != OperationPhase.IDLE,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    val canEject = uiState.writeMode != WriteMode.SAF_COPY &&
                        selectedUsb?.isMassStorage == true
                    WriteProgressCard(
                        state = uiState.writeState,
                        canEject = canEject,
                        isEjecting = uiState.isEjecting,
                        onCancel = onCancelActive,
                        onDismiss = onResetWriteState,
                        onEjectDisk = onEjectDisk
                    )
                }
            }

            // STEP 1: Automatically Detected OTG USB Devices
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
                            Box(modifier = Modifier.weight(1f)) {
                                StepHeader(
                                    stepNumber = "1",
                                    title = "Aygıt Seçimi (USB OTG)",
                                    subtitle = "OTG ile bağlanan USB bellekler otomatik listelenir"
                                )
                            }
                            IconButton(
                                onClick = onRefreshDevices,
                                modifier = Modifier.testTag("refresh_usb_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = stringResource(R.string.cd_refresh_devices),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        if (usbDevices.isEmpty()) {
                            EmptyOtgState(onRefresh = onRefreshDevices)
                        } else {
                            usbDevices.forEach { device ->
                                UsbDeviceCard(
                                    device = device,
                                    isSelected = device.deviceId == uiState.selectedUsbDeviceId,
                                    onSelect = { onSelectUsbDevice(device.deviceId) },
                                    onRequestPermission = { onRequestUsbPermission(device.deviceId) },
                                    onProbe = { onProbeUsbDevice(device.deviceId) }
                                )
                            }
                        }
                    }
                }
            }

            // STEP 2: ISO / IMG Selection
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
                        StepHeader(
                            stepNumber = "2",
                            title = "Önyükleme Seçimi (ISO / IMG)",
                            subtitle = "Sistem imajı seçin; önyükleme yapısı otomatik okunur"
                        )

                        val iso = uiState.selectedIso
                        if (iso == null) {
                            OutlinedButton(
                                onClick = { isoPickerLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .testTag("pick_iso_button"),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("ISO veya IMG Dosyası Seç")
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(MaterialTheme.colorScheme.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (iso.isAnalyzing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp
                                                )
                                            } else {
                                                Icon(
                                                    Icons.Rounded.Album,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = iso.fileName,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = if (iso.sizeBytes > 0) {
                                                    Formatters.formatBytes(iso.sizeBytes)
                                                } else {
                                                    "Boyut okunuyor…"
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(
                                            onClick = { isoPickerLauncher.launch(arrayOf("*/*")) },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("change_iso_button")
                                        ) {
                                            Text("Değiştir")
                                        }
                                    }

                                    val info = iso.iso9660
                                    if (info != null) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            StatusPill(
                                                text = info.detectedOsHint,
                                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                            if (info.isHybridBootable) {
                                                StatusPill(
                                                    text = "Hybrid Boot ✓",
                                                    containerColor = semantic.successContainer,
                                                    contentColor = semantic.success
                                                )
                                            }
                                            if (info.isElToritoBootable) {
                                                StatusPill(
                                                    text = "El Torito",
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                    contentColor = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }

                                        if (info.isLikelyWindowsIso) {
                                            val isSaf = uiState.writeMode == WriteMode.SAF_COPY
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = if (isSaf) semantic.successContainer else semantic.warningContainer,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                                ) {
                                                    Row(verticalAlignment = Alignment.Top) {
                                                        Icon(
                                                            imageVector = if (isSaf) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                                                            contentDescription = null,
                                                            tint = if (isSaf) semantic.success else semantic.warning,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                        Spacer(modifier = Modifier.width(8.dp))
                                                        Text(
                                                            text = if (isSaf) {
                                                                "Windows ISO algılandı: USB'de Ventoy kuruluysa ISO dosyasını doğrudan 'Ventoy' bölümüne kopyalayıp sorunsuz kurulum yapabilirsiniz."
                                                            } else {
                                                                "DİKKAT: Windows ISO'su DD modunda yazılırsa kurulumda 'Medya sürücüsü yok' hatası verir! Araçlar'dan Ventoy kurup 'Ventoy / Klasör Kopyalama (SAF)' modunu seçin."
                                                            },
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = if (isSaf) semantic.success else semantic.warning
                                                        )
                                                    }
                                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        if (!isSaf) {
                                                            TextButton(
                                                                onClick = { onWriteModeChanged(WriteMode.SAF_COPY) },
                                                                modifier = Modifier.heightIn(min = 48.dp)
                                                            ) {
                                                                Text("Ventoy SAF Moduna Geç")
                                                            }
                                                        }
                                                        TextButton(
                                                            onClick = onOpenTools,
                                                            modifier = Modifier.heightIn(min = 48.dp)
                                                        ) {
                                                            Text("Araçlar → Ventoy Kur")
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
                }
            }

            // STEP 3: Write Mode (DD Raw or Ventoy / SAF Copy)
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
                        StepHeader(
                            stepNumber = "3",
                            title = "Yazma Yöntemi",
                            subtitle = "Linux DD veya Ventoy / Klasör kopyalama modunu seçin"
                        )

                        WriteMode.entries.forEach { mode ->
                            val selected = uiState.writeMode == mode
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onWriteModeChanged(mode) }
                                    .testTag("write_mode_${mode.name.lowercase()}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = mode.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = mode.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (selected) {
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = "Seçili",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }

                        AnimatedVisibility(visible = uiState.writeMode == WriteMode.SAF_COPY) {
                            OutlinedButton(
                                onClick = { folderPickerLauncher.launch(null) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 50.dp)
                                    .testTag("pick_target_folder_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Outlined.CreateNewFolder, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = uiState.selectedTargetFolder?.displayName
                                        ?: "Hedef USB / Ventoy Klasörü Seç",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Primary Action CTA
            item {
                val isBusy = uiState.writeState.isActive
                Button(
                    onClick = if (isBusy) onCancelActive else onStartClicked,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .testTag("start_write_button"),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isBusy) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        contentColor = if (isBusy) {
                            MaterialTheme.colorScheme.onError
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        }
                    )
                ) {
                    Icon(
                        imageVector = if (isBusy) Icons.Rounded.Cancel else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when {
                            isBusy -> "İşlemi İptal Et"
                            uiState.writeMode == WriteMode.DD_RAW -> "BAŞLAT — USB'ye Yazdır (DD)"
                            else -> "BAŞLAT — Klasöre Kopyala"
                        },
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (uiState.showConfirmWriteDialog) {
        val isDd = uiState.writeMode == WriteMode.DD_RAW
        val iso = uiState.selectedIso
        AlertDialog(
            onDismissRequest = onDismissConfirm,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = if (isDd) MaterialTheme.colorScheme.error else semantic.warning,
                    modifier = Modifier.size(30.dp)
                )
            },
            title = {
                Text(
                    text = if (isDd) "Tüm USB Verileri Silinecek!" else "Kopyalama Başlatılsın mı?",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = if (isDd) {
                            "UYARI: Hedef USB bellekteki TÜM dosya ve bölümler kalıcı olarak silinecektir. Devam etmeden önce doğru aygıtı seçtiğinizden emin olun."
                        } else {
                            "Seçilen ISO/IMG dosyası hedef klasöre kopyalanacaktır. Mevcut diğer dosyalar korunur."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            KeyValueRow("Mod", uiState.writeMode.shortLabel)
                            KeyValueRow("Kaynak", iso?.fileName ?: "—")
                            if (iso != null && iso.sizeBytes > 0) {
                                KeyValueRow("Boyut", Formatters.formatBytes(iso.sizeBytes), monospaceValue = true)
                            }
                            if (isDd) {
                                KeyValueRow("Hedef USB", selectedUsb?.displayTitle ?: "—")
                                KeyValueRow("VID:PID", selectedUsb?.vidPidHex ?: "—", monospaceValue = true)
                            } else {
                                KeyValueRow("Hedef Klasör", uiState.selectedTargetFolder?.displayName ?: "—")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmStart,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isDd) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("confirm_write_dialog_button")
                ) {
                    Text(if (isDd) "Onayla ve Başlat" else "Kopyalamayı Başlat")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissConfirm) {
                    Text("Vazgeç")
                }
            }
        )
    }
}

@Composable
private fun LiveUsbHeroHeader(
    usbCount: Int,
    hasMassStorage: Boolean,
    onRefresh: () -> Unit
) {
    val semantic = LocalSemanticColors.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_usb_otg_hero),
            contentDescription = stringResource(R.string.cd_usb_illustration),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .height(152.dp)
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(152.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0x880B0F14),
                            Color(0xEE0B0F14)
                        )
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(152.dp)
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xAA0B0F14))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PulsingLedDot(
                        color = if (hasMassStorage) semantic.success else if (usbCount > 0) semantic.warning else MaterialTheme.colorScheme.primary,
                        isActive = true
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (usbCount > 0) "CANLI • $usbCount USB BAĞLI" else "OTG DİNLENİYOR",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Color(0xFFECF2F8)
                    )
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xAA0B0F14),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onRefresh)
                        .testTag("hero_scan_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_devices),
                            tint = Color(0xFF00D1B2),
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Tara",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFECF2F8)
                        )
                    }
                }
            }

            Column {
                Text(
                    text = "BootUSB",
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White
                )
                Text(
                    text = if (usbCount > 0) {
                        "$usbCount OTG USB aygıtı tespit edildi ve yazmaya hazır."
                    } else {
                        "USB belleği OTG kablosu ile takın; sistem otomatik listeleyecektir."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFC5D2E0),
                    maxLines = 2
                )
            }
        }
    }
}

@Composable
private fun EmptyOtgState(onRefresh: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_empty_iso),
                contentDescription = stringResource(R.string.cd_empty_illustration),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Bağlı USB Bellek Yok",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Telefonunuza OTG adaptörüyle USB bellek veya harici disk taktığınızda otomatik listelenir.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                TextButton(
                    onClick = onRefresh,
                    contentPadding = PaddingValues(horizontal = 0.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Aygıtları Şimdi Tara")
                }
            }
        }
    }
}

@Composable
private fun WriteProgressCard(
    state: WriteProgressState,
    canEject: Boolean,
    isEjecting: Boolean,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onEjectDisk: () -> Unit
) {
    val semantic = LocalSemanticColors.current
    val accentColor = when (state.phase) {
        OperationPhase.COMPLETED -> semantic.success
        OperationPhase.ERROR -> MaterialTheme.colorScheme.error
        OperationPhase.CANCELLED -> semantic.warning
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.5.dp, accentColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("write_progress_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (state.phase) {
                    OperationPhase.COMPLETED -> Icon(Icons.Rounded.CheckCircle, null, tint = accentColor)
                    OperationPhase.ERROR -> Icon(Icons.Rounded.ErrorOutline, null, tint = accentColor)
                    OperationPhase.CANCELLED -> Icon(Icons.Rounded.WarningAmber, null, tint = accentColor)
                    else -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                        color = accentColor
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when (state.phase) {
                            OperationPhase.PREPARING -> "Hazırlanıyor…"
                            OperationPhase.WIPING -> "USB Bölümleniyor…"
                            OperationPhase.WRITING -> "USB'ye Yazılıyor…"
                            OperationPhase.COMPLETED -> "İşlem Başarılı!"
                            OperationPhase.CANCELLED -> "İptal Edildi"
                            OperationPhase.ERROR -> "İşlem Başarısız"
                            OperationPhase.IDLE -> ""
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = accentColor
                    )
                    Text(
                        text = state.errorDetail ?: state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = "${(state.progress * 100).toInt()}%",
                    style = MaterialTheme.typography.titleLarge.copy(fontFamily = JetBrainsMonoFamily),
                    color = accentColor
                )
            }

            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = accentColor,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${Formatters.formatBytes(state.bytesProcessed)} / ${Formatters.formatBytes(state.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = buildString {
                        append(Formatters.formatSpeed(state.speedBytesPerSec))
                        val eta = state.etaSeconds
                        if (eta != null && state.isActive) {
                            append(" • Kalan ${Formatters.formatDuration(eta)}")
                        } else if (state.elapsedSeconds > 0) {
                            append(" • ${Formatters.formatDuration(state.elapsedSeconds)}")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            ConsoleLogBox(logLines = state.logLines)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state.isActive) {
                    TextButton(
                        onClick = onCancel,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("cancel_write_button")
                    ) {
                        Text("İptal Et")
                    }
                } else {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isEjecting,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("close_progress_button")
                    ) {
                        Text(stringResource(R.string.action_close_panel))
                    }
                    if (state.phase == OperationPhase.COMPLETED && canEject) {
                        OutlinedButton(
                            onClick = onEjectDisk,
                            enabled = !isEjecting,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("eject_disk_button")
                        ) {
                            if (isEjecting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Eject,
                                    contentDescription = stringResource(R.string.action_eject_disk),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_eject_disk))
                        }
                    }
                }
            }
        }
    }
}
