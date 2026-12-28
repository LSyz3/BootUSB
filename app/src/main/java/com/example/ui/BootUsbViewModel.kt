package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.AppThemeMode
import com.example.data.model.DetectedUsbDevice
import com.example.data.model.ExternalStorageVolume
import com.example.data.model.FormatClusterSize
import com.example.data.model.HardwareEvent
import com.example.data.model.OperationPhase
import com.example.data.model.PartitionSchemeOption
import com.example.data.model.SelectedIsoInfo
import com.example.data.model.Sha256CheckState
import com.example.data.model.TargetFolderInfo
import com.example.data.model.UsbFormatType
import com.example.data.model.VentoyState
import com.example.data.model.WriteMode
import com.example.data.model.WriteProgressState
import com.example.hardware.UsbDeviceMonitor
import com.example.hardware.UsbFormatter
import com.example.hardware.UsbMassStorageDriver
import com.example.iso.ImageWriterEngine
import com.example.iso.IsoAnalyzer
import com.example.iso.VentoyInstaller
import com.example.util.Formatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val selectedUsbDeviceId: Int? = null,
    val selectedIso: SelectedIsoInfo? = null,
    val selectedTargetFolder: TargetFolderInfo? = null,
    val writeMode: WriteMode = WriteMode.DD_RAW,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val lastScanTimestamp: Long = System.currentTimeMillis(),
    val writeState: WriteProgressState = WriteProgressState(),
    val isEjecting: Boolean = false,
    val showConfirmWriteDialog: Boolean = false,
    val formatType: UsbFormatType = UsbFormatType.FAT32,
    val formatLabel: String = "BOOTUSB",
    val formatClusterSize: FormatClusterSize = FormatClusterSize.AUTO,
    val showConfirmFormatDialog: Boolean = false,
    val formatTargetDeviceId: Int? = null,
    val isFormatting: Boolean = false,
    val formatProgress: Float = 0f,
    val formatStatusMessage: String = "",
    val formatError: String? = null,
    val ventoyTargetDeviceId: Int? = null,
    val ventoyState: VentoyState = VentoyState(),
    val sha256State: Sha256CheckState = Sha256CheckState()
)

class BootUsbViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = appContext.getSharedPreferences("bootusb_prefs", Context.MODE_PRIVATE)
    private val monitor = UsbDeviceMonitor(appContext)

    val usbDevices: StateFlow<List<DetectedUsbDevice>> = monitor.usbDevices
    val storageVolumes: StateFlow<List<ExternalStorageVolume>> = monitor.storageVolumes

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    private var activeWriteJob: Job? = null
    private var activeFormatJob: Job? = null
    private var activeVentoyJob: Job? = null
    private var activeSha256Job: Job? = null

    init {
        monitor.start()

        viewModelScope.launch {
            monitor.usbDevices.collect { devices ->
                _uiState.update { state ->
                    val currentValid = devices.any { it.deviceId == state.selectedUsbDeviceId }
                    val autoSelected = if (currentValid) {
                        state.selectedUsbDeviceId
                    } else {
                        devices.firstOrNull { it.isMassStorage }?.deviceId
                            ?: devices.firstOrNull()?.deviceId
                    }
                    val currentFormatValid = devices.any { it.deviceId == state.formatTargetDeviceId && it.isMassStorage }
                    val autoFormatTarget = if (currentFormatValid) {
                        state.formatTargetDeviceId
                    } else {
                        devices.firstOrNull { it.isMassStorage }?.deviceId
                    }
                    val currentVentoyValid = devices.any { it.deviceId == state.ventoyTargetDeviceId && it.isMassStorage }
                    val autoVentoyTarget = if (currentVentoyValid) {
                        state.ventoyTargetDeviceId
                    } else {
                        devices.firstOrNull { it.isMassStorage }?.deviceId
                    }
                    state.copy(
                        selectedUsbDeviceId = autoSelected,
                        formatTargetDeviceId = autoFormatTarget,
                        ventoyTargetDeviceId = autoVentoyTarget,
                        lastScanTimestamp = System.currentTimeMillis()
                    )
                }
            }
        }

        viewModelScope.launch {
            monitor.events.collect { event ->
                when (event) {
                    is HardwareEvent.UsbAttached -> {
                        _snackbarMessages.tryEmit("USB aygıtı algılandı: ${event.deviceName}")
                        monitor.usbDevices.value
                            .firstOrNull { it.isMassStorage && it.hasPermission && it.scsiInfo == null }
                            ?.let { probeUsbDevice(it.deviceId) }
                    }
                    is HardwareEvent.UsbDetached -> {
                        _snackbarMessages.tryEmit("USB aygıtı çıkarıldı: ${event.deviceName}")
                    }
                    is HardwareEvent.UsbPermissionResult -> {
                        if (event.granted) {
                            _snackbarMessages.tryEmit("USB erişim izni verildi: ${event.deviceName}")
                            monitor.usbDevices.value
                                .firstOrNull { it.hasPermission && it.isMassStorage && it.scsiInfo == null }
                                ?.let { probeUsbDevice(it.deviceId) }
                        } else {
                            _snackbarMessages.tryEmit("USB izni reddedildi: ${event.deviceName}")
                        }
                    }
                    is HardwareEvent.StorageChanged -> {
                        val verb = if (event.mounted) "bağlandı" else "çıkarıldı"
                        _snackbarMessages.tryEmit("Harici depolama $verb: ${event.label}")
                    }
                }
            }
        }
    }

    private fun loadInitialState(): MainUiState {
        val themeName = prefs.getString("theme_mode", AppThemeMode.DARK.name)
        return MainUiState(
            themeMode = AppThemeMode.entries.firstOrNull { it.name == themeName } ?: AppThemeMode.DARK
        )
    }

    fun handleAttachIntent(intent: Intent?) {
        monitor.handleAttachIntent(intent)
    }

    fun refreshDevices(showToast: Boolean = false) {
        monitor.scanAll()
        _uiState.update { it.copy(lastScanTimestamp = System.currentTimeMillis()) }
        if (showToast) {
            val usbCount = monitor.usbDevices.value.size
            val volCount = monitor.storageVolumes.value.size
            _snackbarMessages.tryEmit("Tarama tamamlandı: $usbCount USB, $volCount harici birim.")
        }
    }

    fun selectUsbDevice(deviceId: Int) {
        _uiState.update { it.copy(selectedUsbDeviceId = deviceId) }
        val device = monitor.usbDevices.value.firstOrNull { it.deviceId == deviceId }
        if (device != null && device.isMassStorage && device.hasPermission && device.scsiInfo == null) {
            probeUsbDevice(deviceId)
        }
    }

    fun requestUsbPermission(deviceId: Int) {
        val alreadyGranted = monitor.requestPermission(deviceId)
        if (alreadyGranted) {
            probeUsbDevice(deviceId)
        }
    }

    fun probeUsbDevice(deviceId: Int) {
        val usbManager = monitor.usbManager ?: return
        val raw = monitor.findRawUsbDevice(deviceId) ?: return
        if (!usbManager.hasPermission(raw)) {
            monitor.requestPermission(deviceId)
            return
        }
        monitor.markProbing(deviceId, true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                var driver: UsbMassStorageDriver? = null
                try {
                    driver = UsbMassStorageDriver.open(usbManager, raw)
                    Result.success(driver.probeDeviceInfo())
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    runCatching { driver?.close() }
                }
            }
            result.onSuccess { info ->
                monitor.updateScsiInfo(deviceId, info)
                _snackbarMessages.tryEmit("USB kapasitesi okundu: ${Formatters.formatBytes(info.capacityBytes)}")
            }.onFailure { err ->
                val msg = err.message ?: "SCSI bilgisi okunamadı"
                monitor.updateProbeError(deviceId, msg)
                _snackbarMessages.tryEmit(msg)
            }
        }
    }

    fun onIsoSelected(uri: Uri) {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        _uiState.update {
            it.copy(
                selectedIso = SelectedIsoInfo(
                    uriString = uri.toString(),
                    fileName = "Dosya inceleniyor…",
                    sizeBytes = 0L,
                    extension = "",
                    isAnalyzing = true
                )
            )
        }
        viewModelScope.launch {
            val info = runCatching { IsoAnalyzer.inspectSelectedFile(appContext, uri) }
                .getOrNull()
            if (info != null) {
                val isWindows = info.iso9660?.isLikelyWindowsIso == true
                _uiState.update { state ->
                    state.copy(
                        selectedIso = info,
                        writeMode = if (isWindows) WriteMode.SAF_COPY else state.writeMode
                    )
                }
                if (isWindows) {
                    _snackbarMessages.tryEmit("Windows ISO algılandı: Araçlar'dan Ventoy kurup 'Ventoy / SAF' moduyla kopyalayın.")
                } else {
                    _snackbarMessages.tryEmit("İmaj yüklendi: ${info.fileName}")
                }
            } else {
                _uiState.update { it.copy(selectedIso = null) }
                _snackbarMessages.tryEmit("Seçilen dosya okunamadı.")
            }
        }
    }

    fun onTargetFolderSelected(uri: Uri) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            appContext.contentResolver.takePersistableUriPermission(uri, flags)
        }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.lastPathSegment ?: "USB Klasörü")
        val readable = docId.replace(':', '/').ifBlank { "Seçili USB Klasörü" }
        _uiState.update {
            it.copy(
                selectedTargetFolder = TargetFolderInfo(
                    treeUriString = uri.toString(),
                    displayName = readable
                )
            )
        }
        _snackbarMessages.tryEmit("Hedef klasör seçildi: $readable")
    }

    fun setWriteMode(mode: WriteMode) {
        _uiState.update { it.copy(writeMode = mode) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString("theme_mode", mode.name).apply()
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun requestStartWriteConfirmation() {
        val state = _uiState.value
        val iso = state.selectedIso
        if (iso == null || iso.isAnalyzing) {
            _snackbarMessages.tryEmit("Önce bir ISO veya IMG dosyası seçin.")
            return
        }
        if (state.writeMode == WriteMode.DD_RAW) {
            val device = usbDevices.value.firstOrNull { it.deviceId == state.selectedUsbDeviceId }
            if (device == null) {
                _snackbarMessages.tryEmit("Lütfen OTG kablosuyla bir USB bellek bağlayın.")
                return
            }
            if (!device.isMassStorage) {
                _snackbarMessages.tryEmit("Seçili aygıt bir USB depolama birimi (Mass Storage) değil.")
                return
            }
            if (!device.hasPermission) {
                requestUsbPermission(device.deviceId)
                return
            }
        } else {
            if (state.selectedTargetFolder == null) {
                _snackbarMessages.tryEmit("Lütfen hedef USB / Ventoy klasörünü seçin.")
                return
            }
        }
        _uiState.update { it.copy(showConfirmWriteDialog = true) }
    }

    fun dismissConfirmWriteDialog() {
        _uiState.update { it.copy(showConfirmWriteDialog = false) }
    }

    fun startWriteOperation() {
        val state = _uiState.value
        val iso = state.selectedIso ?: return
        _uiState.update { it.copy(showConfirmWriteDialog = false) }

        activeWriteJob?.cancel()
        activeWriteJob = viewModelScope.launch {
            when (state.writeMode) {
                WriteMode.DD_RAW -> {
                    val usbManager = monitor.usbManager ?: return@launch
                    val device = usbDevices.value.firstOrNull { it.deviceId == state.selectedUsbDeviceId } ?: return@launch
                    val rawDevice = monitor.findRawUsbDevice(device.deviceId) ?: return@launch

                    val finalState = ImageWriterEngine.writeRawDd(
                        context = appContext,
                        usbManager = usbManager,
                        usbDevice = rawDevice,
                        iso = iso
                    ) { progressState ->
                        _uiState.update { it.copy(writeState = progressState) }
                    }
                    if (finalState.phase == OperationPhase.COMPLETED) {
                        probeUsbDevice(device.deviceId)
                    }
                }
                WriteMode.SAF_COPY -> {
                    val folder = state.selectedTargetFolder ?: return@launch
                    ImageWriterEngine.copyViaSaf(
                        context = appContext,
                        folder = folder,
                        iso = iso
                    ) { progressState ->
                        _uiState.update { it.copy(writeState = progressState) }
                    }
                }
            }
        }
    }

    fun cancelActiveWrite() {
        activeWriteJob?.cancel()
    }

    fun resetWriteState() {
        if (!_uiState.value.writeState.isActive && !_uiState.value.isEjecting) {
            _uiState.update { it.copy(writeState = WriteProgressState()) }
        }
    }

    fun ejectSelectedDisk() {
        val state = _uiState.value
        if (activeWriteJob?.isActive == true || state.isEjecting) return
        val deviceId = state.selectedUsbDeviceId
        val usbManager = monitor.usbManager
        val rawDevice = deviceId?.let { monitor.findRawUsbDevice(it) }
        if (usbManager == null || rawDevice == null) {
            _snackbarMessages.tryEmit("Çıkartılacak bağlı bir USB bellek bulunamadı.")
            return
        }
        if (!usbManager.hasPermission(rawDevice)) {
            monitor.requestPermission(rawDevice.deviceId)
            return
        }

        _uiState.update { it.copy(isEjecting = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                var driver: UsbMassStorageDriver? = null
                try {
                    driver = UsbMassStorageDriver.open(usbManager, rawDevice)
                    val ejected = driver.ejectMedia()
                    Result.success(ejected)
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    runCatching { driver?.close() }
                }
            }
            _uiState.update { current ->
                current.copy(
                    isEjecting = false,
                    writeState = if (result.isSuccess) WriteProgressState() else current.writeState
                )
            }
            result.onSuccess { hardwareEjected ->
                val msg = if (hardwareEjected) {
                    "Disk güvenle durduruldu ve çıkartıldı. USB belleği artık çıkarabilirsiniz."
                } else {
                    "Önbellek diske yazıldı ve bağlantı kapatıldı. USB belleği güvenle çıkarabilirsiniz."
                }
                _snackbarMessages.tryEmit(msg)
            }.onFailure { err ->
                _snackbarMessages.tryEmit("Disk çıkartılamadı: ${err.message ?: "Bilinmeyen hata"}")
            }
        }
    }

    // --- Tools: USB Formatter (always MBR) ---

    fun setFormatTargetDevice(deviceId: Int) {
        _uiState.update { it.copy(formatTargetDeviceId = deviceId, formatError = null) }
    }

    fun setFormatType(type: UsbFormatType) {
        _uiState.update { state ->
            val adjustedCluster = when {
                type == UsbFormatType.FAT32 && state.formatClusterSize !in listOf(
                    FormatClusterSize.AUTO, FormatClusterSize.KB_16, FormatClusterSize.KB_32
                ) -> FormatClusterSize.AUTO
                type == UsbFormatType.NTFS && state.formatClusterSize == FormatClusterSize.KB_128 ->
                    FormatClusterSize.AUTO
                type == UsbFormatType.EXFAT && (
                    state.formatClusterSize == FormatClusterSize.KB_4 ||
                        state.formatClusterSize == FormatClusterSize.KB_8
                    ) -> FormatClusterSize.AUTO
                else -> state.formatClusterSize
            }
            val maxLabelLen = if (type == UsbFormatType.NTFS) 32 else 11
            state.copy(
                formatType = type,
                formatLabel = state.formatLabel.take(maxLabelLen),
                formatClusterSize = adjustedCluster,
                formatError = null
            )
        }
    }

    fun setFormatLabel(label: String) {
        val maxLen = if (_uiState.value.formatType == UsbFormatType.NTFS) 32 else 11
        _uiState.update { it.copy(formatLabel = label.take(maxLen), formatError = null) }
    }

    fun setFormatClusterSize(clusterSize: FormatClusterSize) {
        _uiState.update { it.copy(formatClusterSize = clusterSize, formatError = null) }
    }

    fun requestFormatConfirmation(deviceId: Int) {
        val device = usbDevices.value.firstOrNull { it.deviceId == deviceId }
        if (device == null) {
            _snackbarMessages.tryEmit("Önce bir USB depolama birimi bağlayın.")
            return
        }
        if (!device.isMassStorage) {
            _snackbarMessages.tryEmit("Seçili aygıt bir USB depolama birimi (Mass Storage) değil.")
            return
        }
        if (!device.hasPermission) {
            requestUsbPermission(deviceId)
            return
        }
        _uiState.update {
            it.copy(
                formatTargetDeviceId = deviceId,
                showConfirmFormatDialog = true,
                formatError = null
            )
        }
    }

    fun dismissFormatDialog() {
        _uiState.update { it.copy(showConfirmFormatDialog = false) }
    }

    fun performFormat() {
        val state = _uiState.value
        val targetId = state.formatTargetDeviceId ?: return
        val usbManager = monitor.usbManager ?: return
        val raw = monitor.findRawUsbDevice(targetId) ?: return
        _uiState.update {
            it.copy(
                showConfirmFormatDialog = false,
                isFormatting = true,
                formatProgress = 0.02f,
                formatStatusMessage = "Biçimlendirme başlatılıyor…",
                formatError = null
            )
        }

        activeFormatJob?.cancel()
        activeFormatJob = viewModelScope.launch {
            val result = try {
                Result.success(
                    UsbFormatter.formatDevice(
                        usbManager = usbManager,
                        usbDevice = raw,
                        formatType = state.formatType,
                        scheme = PartitionSchemeOption.MBR,
                        volumeLabel = state.formatLabel,
                        clusterSize = state.formatClusterSize
                    ) { p, msg ->
                        _uiState.update {
                            it.copy(
                                formatProgress = p.coerceIn(0f, 1f),
                                formatStatusMessage = msg
                            )
                        }
                    }
                )
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isFormatting = false,
                        formatProgress = 0f,
                        formatStatusMessage = "Biçimlendirme iptal edildi."
                    )
                }
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }

            result.onSuccess { res ->
                _uiState.update {
                    it.copy(
                        isFormatting = false,
                        formatProgress = 1f,
                        formatStatusMessage = "Tamamlandı: ${res.summaryMessage}",
                        formatError = null
                    )
                }
                _snackbarMessages.tryEmit("USB biçimlendirildi: ${res.formatType.label} (MBR)")
                probeUsbDevice(targetId)
            }.onFailure { err ->
                val msg = err.message ?: "Biçimlendirme başarısız oldu."
                _uiState.update {
                    it.copy(
                        isFormatting = false,
                        formatProgress = 0f,
                        formatStatusMessage = "",
                        formatError = msg
                    )
                }
                _snackbarMessages.tryEmit(msg)
            }
        }
    }

    // --- Tools: Ventoy Multiboot Installer ---

    fun setVentoyTargetDevice(deviceId: Int) {
        _uiState.update {
            it.copy(
                ventoyTargetDeviceId = deviceId,
                ventoyState = it.ventoyState.copy(errorMessage = null)
            )
        }
    }

    fun onVentoyZipSelected(uri: Uri) {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        var displayName = "ventoy.zip"
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) displayName = c.getString(idx)
                }
            }
        }
        _uiState.update {
            it.copy(
                ventoyState = it.ventoyState.copy(
                    selectedZipUri = uri.toString(),
                    selectedZipName = displayName,
                    errorMessage = null,
                    installedVersion = null
                )
            )
        }
        _snackbarMessages.tryEmit("Ventoy paketi seçildi: $displayName")
    }

    fun requestVentoyInstall(deviceId: Int, fromDownload: Boolean) {
        val device = usbDevices.value.firstOrNull { it.deviceId == deviceId }
        if (device == null) {
            _snackbarMessages.tryEmit("Önce bir USB depolama birimi bağlayın.")
            return
        }
        if (!device.isMassStorage) {
            _snackbarMessages.tryEmit("Seçili aygıt bir USB depolama birimi (Mass Storage) değil.")
            return
        }
        if (!device.hasPermission) {
            requestUsbPermission(deviceId)
            return
        }
        if (!fromDownload && _uiState.value.ventoyState.selectedZipUri == null) {
            _snackbarMessages.tryEmit("Lütfen önce resmi Ventoy ZIP dosyasını seçin.")
            return
        }
        _uiState.update {
            it.copy(
                ventoyTargetDeviceId = deviceId,
                ventoyState = it.ventoyState.copy(
                    showConfirmDialog = true,
                    pendingDownload = fromDownload,
                    errorMessage = null
                )
            )
        }
    }

    fun dismissVentoyDialog() {
        _uiState.update { it.copy(ventoyState = it.ventoyState.copy(showConfirmDialog = false)) }
    }

    fun confirmVentoyInstall() {
        val state = _uiState.value
        val targetId = state.ventoyTargetDeviceId ?: return
        val usbManager = monitor.usbManager ?: return
        val raw = monitor.findRawUsbDevice(targetId) ?: return
        val fromDownload = state.ventoyState.pendingDownload
        val localZipUri = state.ventoyState.selectedZipUri?.let(Uri::parse)
        val localZipName = state.ventoyState.selectedZipName ?: "ventoy.zip"

        _uiState.update {
            it.copy(
                ventoyState = it.ventoyState.copy(
                    showConfirmDialog = false,
                    isRunning = true,
                    progress = 0.01f,
                    statusMessage = "Ventoy kurulumu başlatılıyor…",
                    errorMessage = null,
                    installedVersion = null,
                    logLines = listOf("[${Formatters.nowTimeStamp()}] Ventoy multiboot kurulumu başlatıldı.")
                )
            )
        }

        fun onVentoyProgress(p: Float, status: String, logLine: String?) {
            _uiState.update { cur ->
                val updatedLogs = if (logLine != null) {
                    (cur.ventoyState.logLines + "[${Formatters.nowTimeStamp()}] $logLine").takeLast(80)
                } else {
                    cur.ventoyState.logLines
                }
                cur.copy(
                    ventoyState = cur.ventoyState.copy(
                        progress = p.coerceIn(0f, 1f),
                        statusMessage = status,
                        logLines = updatedLogs
                    )
                )
            }
        }

        activeVentoyJob?.cancel()
        activeVentoyJob = viewModelScope.launch {
            val result = try {
                val res = if (fromDownload) {
                    VentoyInstaller.installFromLatestRelease(
                        context = appContext,
                        usbManager = usbManager,
                        usbDevice = raw,
                        onProgress = ::onVentoyProgress
                    )
                } else {
                    val uri = localZipUri ?: throw IllegalStateException("Yerel ZIP dosyası seçilmedi.")
                    VentoyInstaller.installFromLocalZip(
                        context = appContext,
                        zipUri = uri,
                        zipDisplayName = localZipName,
                        usbManager = usbManager,
                        usbDevice = raw,
                        onProgress = ::onVentoyProgress
                    )
                }
                Result.success(res)
            } catch (ce: CancellationException) {
                _uiState.update { cur ->
                    cur.copy(
                        ventoyState = cur.ventoyState.copy(
                            isRunning = false,
                            progress = 0f,
                            statusMessage = "Ventoy kurulumu iptal edildi.",
                            logLines = cur.ventoyState.logLines + "[${Formatters.nowTimeStamp()}] Kurulum iptal edildi."
                        )
                    )
                }
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }

            result.onSuccess { res ->
                _uiState.update { cur ->
                    cur.copy(
                        ventoyState = cur.ventoyState.copy(
                            isRunning = false,
                            progress = 1f,
                            statusMessage = "Ventoy ${res.version} hazır!",
                            installedVersion = res.version,
                            errorMessage = null
                        )
                    )
                }
                _snackbarMessages.tryEmit("Ventoy ${res.version} USB belleğe kuruldu!")
                probeUsbDevice(targetId)
            }.onFailure { err ->
                val msg = err.message ?: "Ventoy kurulumu başarısız oldu."
                _uiState.update { cur ->
                    cur.copy(
                        ventoyState = cur.ventoyState.copy(
                            isRunning = false,
                            progress = 0f,
                            statusMessage = "",
                            errorMessage = msg,
                            logLines = cur.ventoyState.logLines + "[${Formatters.nowTimeStamp()}] HATA: $msg"
                        )
                    )
                }
                _snackbarMessages.tryEmit(msg)
            }
        }
    }

    fun cancelVentoyInstall() {
        activeVentoyJob?.cancel()
    }

    // --- Tools: SHA-256 Hash Check ---

    fun onSha256FileSelected(uri: Uri) {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        var displayName = "secili_dosya"
        var sizeBytes = 0L
        runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        if (sizeBytes <= 0L) {
            runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) sizeBytes = afd.length
                }
            }
        }

        _uiState.update { cur ->
            cur.copy(
                sha256State = cur.sha256State.copy(
                    fileUri = uri.toString(),
                    fileName = displayName,
                    fileSizeBytes = sizeBytes,
                    isComputing = true,
                    progress = 0f,
                    bytesProcessed = 0L,
                    sha256Hex = null,
                    errorMessage = null
                )
            )
        }
        startSha256Computation(uri, displayName, sizeBytes)
    }

    fun recomputeSha256() {
        val st = _uiState.value.sha256State
        val uriStr = st.fileUri ?: return
        val uri = Uri.parse(uriStr)
        val name = st.fileName ?: "secili_dosya"
        _uiState.update { cur ->
            cur.copy(
                sha256State = cur.sha256State.copy(
                    isComputing = true,
                    progress = 0f,
                    bytesProcessed = 0L,
                    sha256Hex = null,
                    errorMessage = null
                )
            )
        }
        startSha256Computation(uri, name, st.fileSizeBytes)
    }

    private fun startSha256Computation(uri: Uri, fileName: String, sizeBytes: Long) {
        activeSha256Job?.cancel()
        activeSha256Job = viewModelScope.launch {
            val result = try {
                val hex = IsoAnalyzer.computeSha256(
                    context = appContext,
                    uri = uri,
                    knownSizeBytes = sizeBytes
                ) { processed, frac ->
                    _uiState.update { cur ->
                        cur.copy(
                            sha256State = cur.sha256State.copy(
                                bytesProcessed = processed,
                                progress = frac
                            )
                        )
                    }
                }
                Result.success(hex)
            } catch (ce: CancellationException) {
                _uiState.update { cur ->
                    cur.copy(
                        sha256State = cur.sha256State.copy(
                            isComputing = false,
                            progress = 0f,
                            bytesProcessed = 0L,
                            errorMessage = "SHA-256 hesaplama iptal edildi."
                        )
                    )
                }
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }

            result.onSuccess { hex ->
                _uiState.update { cur ->
                    cur.copy(
                        sha256State = cur.sha256State.copy(
                            isComputing = false,
                            progress = 1f,
                            sha256Hex = hex,
                            errorMessage = null
                        )
                    )
                }
                _snackbarMessages.tryEmit("SHA-256 hesaplandı: $fileName")
            }.onFailure { err ->
                val msg = err.message ?: "SHA-256 hesaplanamadı."
                _uiState.update { cur ->
                    cur.copy(
                        sha256State = cur.sha256State.copy(
                            isComputing = false,
                            progress = 0f,
                            errorMessage = msg
                        )
                    )
                }
                _snackbarMessages.tryEmit(msg)
            }
        }
    }

    fun onExpectedSha256Changed(value: String) {
        _uiState.update { cur ->
            cur.copy(
                sha256State = cur.sha256State.copy(expectedSha256 = value)
            )
        }
    }

    fun cancelSha256Check() {
        activeSha256Job?.cancel()
    }

    fun notifyMessage(message: String) {
        _snackbarMessages.tryEmit(message)
    }

    override fun onCleared() {
        activeWriteJob?.cancel()
        activeFormatJob?.cancel()
        activeVentoyJob?.cancel()
        activeSha256Job?.cancel()
        monitor.stop()
        super.onCleared()
    }
}
