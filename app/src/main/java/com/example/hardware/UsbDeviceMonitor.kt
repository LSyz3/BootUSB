package com.example.hardware

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.core.content.ContextCompat
import com.example.data.model.DetectedUsbDevice
import com.example.data.model.ExternalStorageVolume
import com.example.data.model.HardwareEvent
import com.example.data.model.ScsiDeviceInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Automatically detects and monitors OTG USB devices (via [UsbManager]) and
 * removable external storage volumes (via [StorageManager] + media broadcast events).
 */
class UsbDeviceMonitor(private val context: Context) {

    val usbManager: UsbManager? = context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val storageManager: StorageManager? =
        context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager

    private val _usbDevices = MutableStateFlow<List<DetectedUsbDevice>>(emptyList())
    val usbDevices: StateFlow<List<DetectedUsbDevice>> = _usbDevices.asStateFlow()

    private val _storageVolumes = MutableStateFlow<List<ExternalStorageVolume>>(emptyList())
    val storageVolumes: StateFlow<List<ExternalStorageVolume>> = _storageVolumes.asStateFlow()

    private val _events = MutableSharedFlow<HardwareEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<HardwareEvent> = _events.asSharedFlow()

    private val cachedScsiInfo = mutableMapOf<Int, ScsiDeviceInfo>()
    private val probingIds = mutableSetOf<Int>()
    private val probeErrors = mutableMapOf<Int, String>()

    private var registered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val device = intent.extractUsbDevice()
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    scanAll()
                    val label = device?.productName?.takeIf { it.isNotBlank() }
                        ?: device?.deviceName
                        ?: "USB aygıtı"
                    _events.tryEmit(HardwareEvent.UsbAttached(label))
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null) {
                        cachedScsiInfo.remove(device.deviceId)
                        probeErrors.remove(device.deviceId)
                        probingIds.remove(device.deviceId)
                    }
                    scanAll()
                    val label = device?.productName?.takeIf { it.isNotBlank() }
                        ?: device?.deviceName
                        ?: "USB aygıtı"
                    _events.tryEmit(HardwareEvent.UsbDetached(label))
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val label = device?.productName?.takeIf { it.isNotBlank() }
                        ?: device?.deviceName
                        ?: "USB aygıtı"
                    scanAll()
                    _events.tryEmit(HardwareEvent.UsbPermissionResult(label, granted))
                }
            }
        }
    }

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val mounted = intent.action == Intent.ACTION_MEDIA_MOUNTED
            scanStorageVolumes()
            val label = intent.data?.lastPathSegment ?: "Harici depolama"
            _events.tryEmit(HardwareEvent.StorageChanged(label, mounted))
        }
    }

    private val storageVolumeCallback: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) {
                scanStorageVolumes()
                val label = volume.getDescription(context) ?: "Harici depolama"
                _events.tryEmit(
                    HardwareEvent.StorageChanged(
                        label,
                        volume.state == Environment.MEDIA_MOUNTED
                    )
                )
            }
        }
    } else {
        null
    }

    fun start() {
        if (registered) return
        registered = true

        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(
            context,
            usbReceiver,
            usbFilter,
            ContextCompat.RECEIVER_EXPORTED
        )

        val mediaFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(
            context,
            mediaReceiver,
            mediaFilter,
            ContextCompat.RECEIVER_EXPORTED
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val callback = storageVolumeCallback as? StorageManager.StorageVolumeCallback
            if (callback != null) {
                runCatching {
                    storageManager?.registerStorageVolumeCallback(
                        ContextCompat.getMainExecutor(context),
                        callback
                    )
                }
            }
        }

        scanAll()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(usbReceiver) }
        runCatching { context.unregisterReceiver(mediaReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val callback = storageVolumeCallback as? StorageManager.StorageVolumeCallback
            if (callback != null) {
                runCatching { storageManager?.unregisterStorageVolumeCallback(callback) }
            }
        }
    }

    fun scanAll() {
        scanUsbDevices()
        scanStorageVolumes()
    }

    fun scanUsbDevices() {
        val manager = usbManager ?: run {
            _usbDevices.value = emptyList()
            return
        }
        val list = manager.deviceList.values
            .map { device -> mapUsbDevice(manager, device) }
            .sortedWith(
                compareByDescending<DetectedUsbDevice> { it.isMassStorage }
                    .thenByDescending { it.hasPermission }
                    .thenBy { it.displayTitle.lowercase() }
            )
        _usbDevices.value = list
    }

    fun scanStorageVolumes() {
        val sm = storageManager ?: run {
            _storageVolumes.value = emptyList()
            return
        }
        val volumes = runCatching {
            sm.storageVolumes
                .filter { it.isRemovable }
                .mapIndexed { idx, vol -> mapStorageVolume(idx, vol) }
        }.getOrElse { emptyList() }
        _storageVolumes.value = volumes
    }

    fun findRawUsbDevice(deviceId: Int): UsbDevice? {
        return usbManager?.deviceList?.values?.firstOrNull { it.deviceId == deviceId }
    }

    fun requestPermission(deviceId: Int): Boolean {
        val manager = usbManager ?: return false
        val device = findRawUsbDevice(deviceId) ?: return false
        if (manager.hasPermission(device)) {
            scanUsbDevices()
            return true
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, deviceId, intent, flags)
        manager.requestPermission(device, pendingIntent)
        return false
    }

    fun markProbing(deviceId: Int, probing: Boolean) {
        if (probing) {
            probingIds.add(deviceId)
            probeErrors.remove(deviceId)
        } else {
            probingIds.remove(deviceId)
        }
        scanUsbDevices()
    }

    fun updateScsiInfo(deviceId: Int, info: ScsiDeviceInfo) {
        cachedScsiInfo[deviceId] = info
        probeErrors.remove(deviceId)
        probingIds.remove(deviceId)
        scanUsbDevices()
    }

    fun updateProbeError(deviceId: Int, error: String) {
        probeErrors[deviceId] = error
        probingIds.remove(deviceId)
        scanUsbDevices()
    }

    fun handleAttachIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = intent.extractUsbDevice()
            scanAll()
            if (device != null) {
                val label = device.productName?.takeIf { it.isNotBlank() } ?: device.deviceName
                _events.tryEmit(HardwareEvent.UsbAttached(label))
            }
        }
    }

    private fun mapUsbDevice(manager: UsbManager, device: UsbDevice): DetectedUsbDevice {
        val hasPerm = manager.hasPermission(device)
        var isMsc = device.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE
        var isBot = false
        var intfId: Int? = null
        var bulkIn: Int? = null
        var bulkOut: Int? = null
        var subclass = device.deviceSubclass
        var protocol = device.deviceProtocol

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                isMsc = true
                subclass = intf.interfaceSubclass
                protocol = intf.interfaceProtocol
                intfId = intf.id
                if (intf.interfaceSubclass == 0x06 && intf.interfaceProtocol == 0x50) {
                    isBot = true
                }
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                            bulkIn = ep.address
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                            bulkOut = ep.address
                        }
                    }
                }
                if (bulkIn != null && bulkOut != null) break
            }
        }

        val serial = if (hasPerm) runCatching { device.serialNumber }.getOrNull() else null
        return DetectedUsbDevice(
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            productName = runCatching { device.productName.orEmpty() }.getOrDefault(""),
            manufacturerName = runCatching { device.manufacturerName.orEmpty() }.getOrDefault(""),
            vendorId = device.vendorId,
            productId = device.productId,
            serialNumber = serial,
            usbClass = device.deviceClass,
            usbSubclass = subclass,
            usbProtocol = protocol,
            isMassStorage = isMsc,
            isBulkOnlyTransport = isBot || (isMsc && bulkIn != null && bulkOut != null),
            hasPermission = hasPerm,
            interfaceId = intfId,
            bulkInAddress = bulkIn,
            bulkOutAddress = bulkOut,
            interfaceCount = device.interfaceCount,
            version = runCatching { device.version }.getOrDefault("2.0"),
            scsiInfo = cachedScsiInfo[device.deviceId],
            isProbing = probingIds.contains(device.deviceId),
            probeError = probeErrors[device.deviceId]
        )
    }

    private fun mapStorageVolume(index: Int, volume: StorageVolume): ExternalStorageVolume {
        val desc = runCatching { volume.getDescription(context) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Harici Depolama #${index + 1}"
        val uuid = runCatching { volume.uuid }.getOrNull()
        val state = runCatching { volume.state }.getOrDefault(Environment.MEDIA_UNKNOWN)
        val mounted = state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
        val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { volume.directory }.getOrNull()
        } else {
            null
        }
        var total: Long? = null
        var free: Long? = null
        if (mounted && dir != null) {
            runCatching {
                val stat = StatFs(dir.absolutePath)
                total = stat.totalBytes
                free = stat.availableBytes
            }
        }
        val id = uuid ?: "${desc}_${index}"
        return ExternalStorageVolume(
            id = id,
            description = desc,
            uuid = uuid,
            isRemovable = volume.isRemovable,
            isPrimary = volume.isPrimary,
            state = state,
            isMounted = mounted,
            directoryPath = dir?.absolutePath,
            totalBytes = total,
            freeBytes = free
        )
    }

    @Suppress("DEPRECATION")
    private fun Intent.extractUsbDevice(): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.aistudio.bootusb.krmvtz.USB_PERMISSION"
    }
}
