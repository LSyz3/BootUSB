package com.example.data.model

import androidx.compose.runtime.Immutable

enum class WriteMode(val label: String, val shortLabel: String, val description: String) {
    DD_RAW(
        label = "DD / Ham Yazma (Linux ISO → USB)",
        shortLabel = "DD Ham",
        description = "Linux Hybrid ISO ve IMG dosyalarını doğrudan sektör bazında USB belleğe yazar (Rufus DD modu)."
    ),
    SAF_COPY(
        label = "Ventoy / Klasör Kopyalama (SAF)",
        shortLabel = "Ventoy SAF",
        description = "Android'in bağladığı USB belleğe veya Ventoy klasörüne ISO dosyasını güvenli biçimde kopyalar."
    )
}

enum class PartitionSchemeOption(val label: String, val targetSystem: String) {
    GPT(label = "GPT", targetSystem = "UEFI (non CSM)"),
    MBR(label = "MBR", targetSystem = "BIOS veya UEFI-CSM")
}

enum class UsbFormatType(val label: String, val subtitle: String) {
    FAT32(
        label = "FAT32",
        subtitle = "UEFI, BIOS, TV ve araç teypleriyle uyumlu. Maks. tek dosya: 4 GB."
    ),
    EXFAT(
        label = "exFAT",
        subtitle = "4 GB üzeri dosyaları destekler. Windows, Mac, Android ve Ventoy için ideal."
    ),
    NTFS(
        label = "NTFS",
        subtitle = "Windows varsayılanı (NTFS 3.1). 4 GB üzeri dosyaları tek parça tutar."
    ),
    WIPE_RAW(
        label = "Temizle (RAW)",
        subtitle = "Bölüm tablosunu ve ilk 1 MB'ı sıfırlar (biçimlendirilmemiş bırakır)."
    )
}

enum class FormatClusterSize(val bytes: Int?, val label: String) {
    AUTO(null, "Otomatik"),
    KB_4(4 * 1024, "4 KB"),
    KB_8(8 * 1024, "8 KB"),
    KB_16(16 * 1024, "16 KB"),
    KB_32(32 * 1024, "32 KB"),
    KB_64(64 * 1024, "64 KB"),
    KB_128(128 * 1024, "128 KB")
}

enum class AppThemeMode(val label: String) {
    DARK("Koyu"),
    LIGHT("Açık"),
    SYSTEM("Sistem")
}

@Immutable
data class PartitionEntryInfo(
    val index: Int,
    val typeLabel: String,
    val startLba: Long,
    val sizeBytes: Long,
    val bootable: Boolean
)

@Immutable
data class PartitionTableSummary(
    val scheme: String, // "GPT", "MBR", "EMPTY", "UNKNOWN"
    val bootSignatureValid: Boolean,
    val rawDescription: String,
    val entries: List<PartitionEntryInfo> = emptyList()
)

@Immutable
data class ScsiDeviceInfo(
    val vendor: String,
    val product: String,
    val revision: String,
    val blockCount: Long,
    val blockSizeBytes: Int,
    val capacityBytes: Long,
    val partitionTable: PartitionTableSummary? = null
)

@Immutable
data class DetectedUsbDevice(
    val deviceId: Int,
    val deviceName: String,
    val productName: String,
    val manufacturerName: String,
    val vendorId: Int,
    val productId: Int,
    val serialNumber: String?,
    val usbClass: Int,
    val usbSubclass: Int,
    val usbProtocol: Int,
    val isMassStorage: Boolean,
    val isBulkOnlyTransport: Boolean,
    val hasPermission: Boolean,
    val interfaceId: Int?,
    val bulkInAddress: Int?,
    val bulkOutAddress: Int?,
    val interfaceCount: Int,
    val version: String,
    val scsiInfo: ScsiDeviceInfo? = null,
    val isProbing: Boolean = false,
    val probeError: String? = null
) {
    val displayTitle: String
        get() = productName.ifBlank {
            manufacturerName.ifBlank {
                if (isMassStorage) "USB Mass Storage" else "USB Aygıtı"
            }
        }

    val vidPidHex: String
        get() = "%04X:%04X".format(vendorId, productId)
}

@Immutable
data class ExternalStorageVolume(
    val id: String,
    val description: String,
    val uuid: String?,
    val isRemovable: Boolean,
    val isPrimary: Boolean,
    val state: String,
    val isMounted: Boolean,
    val directoryPath: String?,
    val totalBytes: Long?,
    val freeBytes: Long?
)

@Immutable
data class Iso9660Info(
    val isValidIso9660: Boolean,
    val volumeId: String,
    val systemId: String,
    val publisherId: String,
    val creationDate: String,
    val isElToritoBootable: Boolean,
    val hasMbrSignature: Boolean,
    val hasGptHeader: Boolean,
    val isHybridBootable: Boolean,
    val detectedOsHint: String,
    val isLikelyWindowsIso: Boolean
)

@Immutable
data class SelectedIsoInfo(
    val uriString: String,
    val fileName: String,
    val sizeBytes: Long,
    val extension: String,
    val iso9660: Iso9660Info? = null,
    val isAnalyzing: Boolean = false
)

@Immutable
data class TargetFolderInfo(
    val treeUriString: String,
    val displayName: String
)

enum class OperationPhase {
    IDLE,
    PREPARING,
    WIPING,
    WRITING,
    COMPLETED,
    CANCELLED,
    ERROR
}

@Immutable
data class WriteProgressState(
    val phase: OperationPhase = OperationPhase.IDLE,
    val progress: Float = 0f,
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val elapsedSeconds: Long = 0L,
    val etaSeconds: Long? = null,
    val statusMessage: String = "",
    val errorDetail: String? = null,
    val logLines: List<String> = emptyList()
) {
    val isActive: Boolean
        get() = phase == OperationPhase.PREPARING ||
            phase == OperationPhase.WIPING ||
            phase == OperationPhase.WRITING
}

@Immutable
data class VentoyState(
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val installedVersion: String? = null,
    val selectedZipName: String? = null,
    val selectedZipUri: String? = null,
    val logLines: List<String> = emptyList(),
    val showConfirmDialog: Boolean = false,
    val pendingDownload: Boolean = false
)

@Immutable
data class Sha256CheckState(
    val fileUri: String? = null,
    val fileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val isComputing: Boolean = false,
    val progress: Float = 0f,
    val bytesProcessed: Long = 0L,
    val sha256Hex: String? = null,
    val expectedSha256: String = "",
    val errorMessage: String? = null
)

sealed interface HardwareEvent {
    data class UsbAttached(val deviceName: String) : HardwareEvent
    data class UsbDetached(val deviceName: String) : HardwareEvent
    data class UsbPermissionResult(val deviceName: String, val granted: Boolean) : HardwareEvent
    data class StorageChanged(val label: String, val mounted: Boolean) : HardwareEvent
}
