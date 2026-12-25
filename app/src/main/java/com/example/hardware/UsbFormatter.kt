package com.example.hardware

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.example.data.model.FormatClusterSize
import com.example.data.model.PartitionSchemeOption
import com.example.data.model.UsbFormatType
import com.example.iso.Fat32UsbWriter
import com.example.iso.NtfsCore
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale

/**
 * Pure-Kotlin USB Mass Storage formatter supporting FAT32, exFAT (MS exFAT 1.00 spec),
 * NTFS 3.1 (via [NtfsCore]), and RAW wipe (clearing MBR/GPT headers and the first 1 MiB).
 */
object UsbFormatter {

    private const val SECTOR_SIZE = 512
    private const val PART_START_LBA = 2048L // 1 MiB aligned
    private const val RESERVED_SECTORS_FAT32 = 32
    private const val NUM_FATS_FAT32 = 2
    private const val EXFAT_FAT_OFFSET = 24
    private const val EXFAT_MIN_SECTORS = 65536L // 32 MiB minimum sanity threshold

    data class FormatResult(
        val formatType: UsbFormatType,
        val scheme: PartitionSchemeOption,
        val volumeLabel: String,
        val totalCapacityBytes: Long,
        val clusterBytes: Int,
        val durationSeconds: Long,
        val summaryMessage: String
    )

    internal data class ExfatGeometry(
        val spcShift: Int,
        val spc: Int,
        val fatOffset: Int,
        val fatLength: Int,
        val clusterHeapOffset: Int,
        val clusterCount: Long,
        val bitmapBytes: Long,
        val bitmapClusters: Int,
        val upCaseStartCluster: Long,
        val upCaseClusters: Int,
        val rootStartCluster: Long,
        val totalSystemClusters: Int
    )

    suspend fun formatDevice(
        usbManager: UsbManager,
        usbDevice: UsbDevice,
        formatType: UsbFormatType,
        scheme: PartitionSchemeOption,
        volumeLabel: String,
        clusterSize: FormatClusterSize,
        onProgress: (Float, String) -> Unit
    ): FormatResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val labelClean = if (formatType == UsbFormatType.NTFS) {
            sanitizeNtfsLabelString(volumeLabel)
        } else {
            sanitizeLabelString(volumeLabel)
        }
        val label11 = Fat32UsbWriter.sanitizeVolumeLabel(labelClean)
        var driver: UsbMassStorageDriver? = null

        try {
            onProgress(0.05f, "USB bellek bağlantısı açılıyor…")
            driver = UsbMassStorageDriver.open(usbManager, usbDevice)
            val info = driver.probeDeviceInfo()
            if (info.blockSizeBytes != SECTOR_SIZE) {
                throw IOException("Desteklenmeyen sektör boyutu: ${info.blockSizeBytes} bayt (512 bekleniyor).")
            }
            val totalBlocks = info.blockCount
            val totalBytes = info.capacityBytes

            currentCoroutineContext().ensureActive()

            val result = when (formatType) {
                UsbFormatType.WIPE_RAW -> {
                    onProgress(0.15f, "İlk 1 MB ve bölüm tabloları sıfırlanıyor…")
                    driver.wipeFirstMegabyte { p ->
                        onProgress(0.15f + p * 0.78f, "Sıfırlanıyor… ${(p * 100).toInt()}%")
                    }
                    onProgress(0.96f, "Önbellek diske yazılıyor…")
                    driver.syncCache()
                    val dur = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                    FormatResult(
                        formatType = formatType,
                        scheme = scheme,
                        volumeLabel = "",
                        totalCapacityBytes = totalBytes,
                        clusterBytes = 0,
                        durationSeconds = dur,
                        summaryMessage = "İlk 1 MB sıfırlandı (RAW)."
                    )
                }

                UsbFormatType.FAT32 -> {
                    val (clusterBytes, dur) = formatFat32(
                        driver = driver,
                        totalBlocks = totalBlocks,
                        scheme = scheme,
                        labelClean = labelClean,
                        label11 = label11,
                        clusterSize = clusterSize,
                        startMs = startMs,
                        onProgress = onProgress
                    )
                    FormatResult(
                        formatType = formatType,
                        scheme = scheme,
                        volumeLabel = labelClean,
                        totalCapacityBytes = totalBytes,
                        clusterBytes = clusterBytes,
                        durationSeconds = dur,
                        summaryMessage = "FAT32 (${scheme.label}) • Etiket: $labelClean • Küme: ${clusterBytes / 1024} KB"
                    )
                }

                UsbFormatType.EXFAT -> {
                    val (clusterBytes, dur) = formatExfat(
                        driver = driver,
                        totalBlocks = totalBlocks,
                        scheme = scheme,
                        labelClean = labelClean,
                        clusterSize = clusterSize,
                        startMs = startMs,
                        onProgress = onProgress
                    )
                    FormatResult(
                        formatType = formatType,
                        scheme = scheme,
                        volumeLabel = labelClean,
                        totalCapacityBytes = totalBytes,
                        clusterBytes = clusterBytes,
                        durationSeconds = dur,
                        summaryMessage = "exFAT (${scheme.label}) • Etiket: $labelClean • Küme: ${clusterBytes / 1024} KB"
                    )
                }

                UsbFormatType.NTFS -> {
                    val (clusterBytes, dur) = formatNtfs(
                        driver = driver,
                        totalBlocks = totalBlocks,
                        scheme = scheme,
                        labelClean = labelClean,
                        clusterSize = clusterSize,
                        startMs = startMs,
                        onProgress = onProgress
                    )
                    FormatResult(
                        formatType = formatType,
                        scheme = scheme,
                        volumeLabel = labelClean,
                        totalCapacityBytes = totalBytes,
                        clusterBytes = clusterBytes,
                        durationSeconds = dur,
                        summaryMessage = "NTFS 3.1 (${scheme.label}) • Etiket: $labelClean • Küme: ${clusterBytes / 1024} KB"
                    )
                }
            }

            onProgress(1f, "Biçimlendirme tamamlandı: ${Formatters.formatBytes(totalBytes)}")
            result
        } finally {
            runCatching { driver?.close() }
        }
    }

    // -------------------------------------------------------------------------
    // FAT32 Formatting
    // -------------------------------------------------------------------------

    private suspend fun formatFat32(
        driver: UsbMassStorageDriver,
        totalBlocks: Long,
        scheme: PartitionSchemeOption,
        labelClean: String,
        label11: ByteArray,
        clusterSize: FormatClusterSize,
        startMs: Long,
        onProgress: (Float, String) -> Unit
    ): Pair<Int, Long> {
        if (scheme == PartitionSchemeOption.MBR && totalBlocks > 0xFFFFFFFFL) {
            throw IOException("2 TB üzeri diskler MBR bölüm düzenini desteklemez. Lütfen GPT seçin.")
        }
        val usableEndExclusive = if (scheme == PartitionSchemeOption.GPT) {
            totalBlocks - 34L
        } else {
            totalBlocks
        }
        val partSectors = (usableEndExclusive - PART_START_LBA).coerceAtMost(0xFFFFFFFFL)
        val partEndLba = PART_START_LBA + partSectors - 1L
        if (partSectors < 131072L) {
            throw IOException("USB kapasitesi FAT32 için çok küçük (en az ~64 MB gerekli).")
        }

        val (spc, fatSize, clusterCount) = Fat32UsbWriter.computeFat32Geometry(
            partSectors = partSectors,
            preferredClusterBytes = clusterSize.bytes
        )
        val clusterBytes = spc * SECTOR_SIZE
        val rootCluster = 2L
        val freeClusters = (clusterCount - 1L).coerceAtLeast(0L)

        onProgress(0.15f, "Bölüm tablosu (${scheme.label}) yazılıyor…")
        currentCoroutineContext().ensureActive()
        if (scheme == PartitionSchemeOption.GPT) {
            Fat32UsbWriter.writeGptTables(
                driver = driver,
                totalBlocks = totalBlocks,
                partStartLba = PART_START_LBA,
                partEndLba = partEndLba,
                partName = labelClean
            )
        } else {
            Fat32UsbWriter.writeMbrTable(
                driver = driver,
                startLba = PART_START_LBA,
                sectors = partSectors,
                partitionType = 0x0C
            )
        }

        onProgress(0.30f, "FAT32 önyükleme sektörü hazırlanıyor…")
        currentCoroutineContext().ensureActive()
        // Zero reserved area first to remove any stale filesystem signatures
        val zeroReserved = ByteArray(RESERVED_SECTORS_FAT32 * SECTOR_SIZE)
        driver.writeBlocks(PART_START_LBA, zeroReserved, zeroReserved.size)

        val vbr = Fat32UsbWriter.buildFat32BootSector(
            partStartLba = PART_START_LBA,
            partSectors = partSectors,
            spc = spc,
            fatSize = fatSize,
            rootCluster = rootCluster,
            volumeLabel11 = label11
        )
        val fsInfo = Fat32UsbWriter.buildFsInfoSector(
            freeClusters = freeClusters,
            nextFreeCluster = 3L
        )
        driver.writeBlocks(PART_START_LBA, vbr, SECTOR_SIZE)
        driver.writeBlocks(PART_START_LBA + 1L, fsInfo, SECTOR_SIZE)
        driver.writeBlocks(PART_START_LBA + 6L, vbr, SECTOR_SIZE)
        driver.writeBlocks(PART_START_LBA + 7L, fsInfo, SECTOR_SIZE)

        onProgress(0.50f, "FAT32 tabloları oluşturuluyor…")
        currentCoroutineContext().ensureActive()
        val fatStartLba = PART_START_LBA + RESERVED_SECTORS_FAT32
        Fat32UsbWriter.writeFatTables(
            driver = driver,
            fatStartLba = fatStartLba,
            fatSizeSectors = fatSize,
            usedClustersEnd = 3L,
            chainEnds = setOf(rootCluster)
        )

        onProgress(0.85f, "Kök dizin ve birim etiketi yazılıyor…")
        currentCoroutineContext().ensureActive()
        val dataStartLba = fatStartLba + (NUM_FATS_FAT32 * fatSize)
        val rootBuf = ByteArray(clusterBytes)
        // Write optional 32-byte Volume Label entry (attribute 0x08) at start of root directory
        System.arraycopy(label11, 0, rootBuf, 0, 11)
        rootBuf[11] = 0x08.toByte()
        driver.writeBlocks(dataStartLba, rootBuf, rootBuf.size)

        onProgress(0.95f, "Önbellek diske yazılıyor…")
        driver.syncCache()

        val dur = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        return clusterBytes to dur
    }

    // -------------------------------------------------------------------------
    // exFAT Formatting (MS exFAT 1.00 Specification)
    // -------------------------------------------------------------------------

    private suspend fun formatExfat(
        driver: UsbMassStorageDriver,
        totalBlocks: Long,
        scheme: PartitionSchemeOption,
        labelClean: String,
        clusterSize: FormatClusterSize,
        startMs: Long,
        onProgress: (Float, String) -> Unit
    ): Pair<Int, Long> {
        if (scheme == PartitionSchemeOption.MBR && totalBlocks > 0xFFFFFFFFL) {
            throw IOException("2 TB üzeri diskler MBR bölüm düzenini desteklemez. Lütfen GPT seçin.")
        }
        val usableEndExclusive = if (scheme == PartitionSchemeOption.GPT) {
            totalBlocks - 34L
        } else {
            totalBlocks
        }
        val volumeLength = usableEndExclusive - PART_START_LBA
        val partEndLba = usableEndExclusive - 1L
        if (volumeLength < EXFAT_MIN_SECTORS) {
            throw IOException("USB kapasitesi exFAT için çok küçük (en az ~32 MB gerekli).")
        }

        val upCaseBytes = buildExfatUpcaseTable()
        val upCaseChecksum = computeExfatUpcaseChecksum(upCaseBytes)
        val geo = computeExfatGeometry(
            volumeLength = volumeLength,
            preferredClusterBytes = clusterSize.bytes,
            upCaseSizeBytes = upCaseBytes.size
        )
        val clusterBytes = geo.spc * SECTOR_SIZE

        onProgress(0.12f, "Bölüm tablosu (${scheme.label}) yazılıyor…")
        currentCoroutineContext().ensureActive()
        if (scheme == PartitionSchemeOption.GPT) {
            Fat32UsbWriter.writeGptTables(
                driver = driver,
                totalBlocks = totalBlocks,
                partStartLba = PART_START_LBA,
                partEndLba = partEndLba,
                partName = labelClean
            )
        } else {
            Fat32UsbWriter.writeMbrTable(
                driver = driver,
                startLba = PART_START_LBA,
                sectors = volumeLength,
                partitionType = 0x07 // exFAT / NTFS / HPFS
            )
        }

        onProgress(0.28f, "exFAT ana ve yedek önyükleme bölgeleri yazılıyor…")
        currentCoroutineContext().ensureActive()
        formatExfatPartitionRange(
            driver = driver,
            partStartLba = PART_START_LBA,
            volumeLength = volumeLength,
            labelClean = labelClean,
            clusterSize = clusterSize,
            onProgress = onProgress
        )

        onProgress(0.95f, "Önbellek diske yazılıyor…")
        driver.syncCache()

        val dur = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        return clusterBytes to dur
    }

    /**
     * Formats an existing partition range `[partStartLba, partStartLba + volumeLength)` as MS exFAT 1.00
     * without touching the MBR/GPT table. Used by both [formatExfat] and the Ventoy installer.
     */
    internal suspend fun formatExfatPartitionRange(
        driver: UsbMassStorageDriver,
        partStartLba: Long,
        volumeLength: Long,
        labelClean: String,
        clusterSize: FormatClusterSize = FormatClusterSize.AUTO,
        onProgress: (Float, String) -> Unit
    ): Int {
        if (volumeLength < EXFAT_MIN_SECTORS) {
            throw IOException("Bölüm kapasitesi exFAT için çok küçük (en az ~32 MB gerekli).")
        }
        val upCaseBytes = buildExfatUpcaseTable()
        val upCaseChecksum = computeExfatUpcaseChecksum(upCaseBytes)
        val geo = computeExfatGeometry(
            volumeLength = volumeLength,
            preferredClusterBytes = clusterSize.bytes,
            upCaseSizeBytes = upCaseBytes.size
        )
        val clusterBytes = geo.spc * SECTOR_SIZE

        val bootRegion = buildExfatBootRegion(
            partitionOffset = partStartLba,
            volumeLength = volumeLength,
            geo = geo
        )
        driver.writeBlocks(partStartLba, bootRegion, bootRegion.size)
        driver.writeBlocks(partStartLba + 12L, bootRegion, bootRegion.size)

        onProgress(0.45f, "exFAT FAT tablosu oluşturuluyor…")
        currentCoroutineContext().ensureActive()
        writeExfatFat(
            driver = driver,
            fatStartLba = partStartLba + geo.fatOffset,
            geo = geo
        )

        val clusterHeapStartLba = partStartLba + geo.clusterHeapOffset
        fun clusterToLba(cluster: Long): Long = clusterHeapStartLba + (cluster - 2L) * geo.spc

        onProgress(0.68f, "Tahsis bit eşlemi (Allocation Bitmap) yazılıyor…")
        currentCoroutineContext().ensureActive()
        writeExfatAllocationBitmap(
            driver = driver,
            bitmapStartLba = clusterToLba(2L),
            geo = geo,
            clusterBytes = clusterBytes
        )

        onProgress(0.80f, "Up-case tablosu yazılıyor…")
        currentCoroutineContext().ensureActive()
        val upCaseTotalBytes = geo.upCaseClusters * clusterBytes
        val upCasePadded = ByteArray(upCaseTotalBytes)
        System.arraycopy(upCaseBytes, 0, upCasePadded, 0, upCaseBytes.size)
        writeAlignedChunked(driver, clusterToLba(geo.upCaseStartCluster), upCasePadded)

        onProgress(0.88f, "Kök dizin ve birim etiketi yazılıyor…")
        currentCoroutineContext().ensureActive()
        val rootDir = buildExfatRootDirectory(
            clusterBytes = clusterBytes,
            label = labelClean,
            bitmapBytes = geo.bitmapBytes,
            upCaseStartCluster = geo.upCaseStartCluster,
            upCaseBytesLength = upCaseBytes.size.toLong(),
            upCaseChecksum = upCaseChecksum
        )
        writeAlignedChunked(driver, clusterToLba(geo.rootStartCluster), rootDir)
        return clusterBytes
    }

    internal fun computeExfatGeometry(
        volumeLength: Long,
        preferredClusterBytes: Int?,
        upCaseSizeBytes: Int
    ): ExfatGeometry {
        val spcShift = chooseExfatSpcShift(volumeLength, preferredClusterBytes)
        val spc = 1 shl spcShift
        val clusterBytes = spc * SECTOR_SIZE

        // Fixed-point iteration for fatLength & clusterHeapOffset aligned to cluster size
        var fatLength = 1
        var clusterHeapOffset = alignUp(EXFAT_FAT_OFFSET + fatLength, spc)
        var clusterCount = (volumeLength - clusterHeapOffset) / spc
        repeat(6) {
            fatLength = (((clusterCount + 2L) * 4L + SECTOR_SIZE - 1L) / SECTOR_SIZE).toInt()
            clusterHeapOffset = alignUp(EXFAT_FAT_OFFSET + fatLength, spc)
            clusterCount = (volumeLength - clusterHeapOffset) / spc
        }

        if (clusterCount < 16L || clusterCount > 0xFFFFFFF5L) {
            throw IOException("USB kapasitesi seçilen küme boyutuyla exFAT için uygun değil.")
        }

        val bitmapBytes = (clusterCount + 7L) / 8L
        val bitmapClusters = ((bitmapBytes + clusterBytes - 1L) / clusterBytes).toInt().coerceAtLeast(1)
        val upCaseClusters = ((upCaseSizeBytes.toLong() + clusterBytes - 1L) / clusterBytes).toInt().coerceAtLeast(1)
        val upCaseStartCluster = 2L + bitmapClusters
        val rootStartCluster = upCaseStartCluster + upCaseClusters
        val totalSystemClusters = bitmapClusters + upCaseClusters + 1

        if (clusterCount <= totalSystemClusters.toLong()) {
            throw IOException("USB bellek exFAT sistem tabloları için yetersiz.")
        }

        return ExfatGeometry(
            spcShift = spcShift,
            spc = spc,
            fatOffset = EXFAT_FAT_OFFSET,
            fatLength = fatLength,
            clusterHeapOffset = clusterHeapOffset,
            clusterCount = clusterCount,
            bitmapBytes = bitmapBytes,
            bitmapClusters = bitmapClusters,
            upCaseStartCluster = upCaseStartCluster,
            upCaseClusters = upCaseClusters,
            rootStartCluster = rootStartCluster,
            totalSystemClusters = totalSystemClusters
        )
    }

    private fun chooseExfatSpcShift(volumeLength: Long, preferredClusterBytes: Int?): Int {
        if (preferredClusterBytes != null && preferredClusterBytes >= 4096) {
            val spc = preferredClusterBytes / SECTOR_SIZE
            var shift = 0
            var v = 1
            while (v < spc && shift < 12) {
                v = v shl 1
                shift++
            }
            return shift.coerceIn(3, 12)
        }
        val volumeBytes = volumeLength * SECTOR_SIZE
        val mb256 = 256L * 1024L * 1024L
        val gb32 = 32L * 1024L * 1024L * 1024L
        return when {
            volumeBytes <= mb256 -> 3 // 4 KB
            volumeBytes <= gb32 -> 6  // 32 KB
            else -> 8                 // 128 KB
        }
    }

    private fun alignUp(value: Int, alignment: Int): Int {
        val rem = value % alignment
        return if (rem == 0) value else value + (alignment - rem)
    }

    internal fun buildExfatBootRegion(
        partitionOffset: Long,
        volumeLength: Long,
        geo: ExfatGeometry
    ): ByteArray {
        val region = ByteArray(12 * SECTOR_SIZE)
        val bb = ByteBuffer.wrap(region).order(ByteOrder.LITTLE_ENDIAN)

        // Sector 0: Main Boot Sector
        region[0] = 0xEB.toByte()
        region[1] = 0x76.toByte()
        region[2] = 0x90.toByte()
        System.arraycopy("EXFAT   ".toByteArray(Charsets.US_ASCII), 0, region, 3, 8)
        // Bytes 11..63 must be zero (already zero-initialized)
        bb.putLong(64, partitionOffset)
        bb.putLong(72, volumeLength)
        bb.putInt(80, geo.fatOffset)
        bb.putInt(84, geo.fatLength)
        bb.putInt(88, geo.clusterHeapOffset)
        bb.putInt(92, geo.clusterCount.toInt())
        bb.putInt(96, geo.rootStartCluster.toInt())
        bb.putInt(100, (System.currentTimeMillis() and 0xFFFFFFFFL).toInt()) // VolumeSerialNumber
        bb.putShort(104, 0x0100.toShort()) // FileSystemRevision 1.00
        bb.putShort(106, 0) // VolumeFlags
        region[108] = 9.toByte() // BytesPerSectorShift (512)
        region[109] = geo.spcShift.toByte()
        region[110] = 1.toByte() // NumberOfFats
        region[111] = 0x80.toByte() // DriveSelect
        region[112] = 0.toByte() // PercentInUse
        region[510] = 0x55.toByte()
        region[511] = 0xAA.toByte()

        // Sectors 1..8: Extended Boot Sectors with 0xAA550000 signature at bytes 508..511
        for (sec in 1..8) {
            val base = sec * SECTOR_SIZE
            bb.putInt(base + 508, 0xAA550000.toInt())
        }
        // Sectors 9 (OEM parameters) and 10 (reserved) remain zero.

        // Sector 11: Boot Checksum (repeated 128 times little-endian)
        val checksum = computeExfatBootChecksum(region)
        val checksumBase = 11 * SECTOR_SIZE
        for (i in 0 until (SECTOR_SIZE / 4)) {
            bb.putInt(checksumBase + i * 4, checksum)
        }
        return region
    }

    /**
     * MS exFAT 1.00 Boot Region checksum computed over sectors 0..10 (5632 bytes),
     * skipping VolumeFlags (106, 107) and PercentInUse (112).
     */
    internal fun computeExfatBootChecksum(bootRegionSectors0to10: ByteArray): Int {
        val len = 11 * SECTOR_SIZE
        var sum = 0L
        for (i in 0 until len) {
            if (i == 106 || i == 107 || i == 112) continue
            val rotated = ((if ((sum and 1L) != 0L) 0x80000000L else 0L) + (sum ushr 1)) and 0xFFFFFFFFL
            sum = (rotated + (bootRegionSectors0to10[i].toLong() and 0xFFL)) and 0xFFFFFFFFL
        }
        return sum.toInt()
    }

    /**
     * MS exFAT 1.00 Up-case table checksum (32-bit rotate-right additive hash).
     */
    internal fun computeExfatUpcaseChecksum(upCaseBytes: ByteArray): Int {
        var sum = 0L
        for (b in upCaseBytes) {
            val rotated = ((if ((sum and 1L) != 0L) 0x80000000L else 0L) + (sum ushr 1)) and 0xFFFFFFFFL
            sum = (rotated + (b.toLong() and 0xFFL)) and 0xFFFFFFFFL
        }
        return sum.toInt()
    }

    /**
     * Builds a spec-compliant compressed MS exFAT Up-case Table covering BMP U+0000..U+FFFF
     * using locale-independent Unicode uppercase mapping and RLE (0xFFFF) compression.
     */
    internal fun buildExfatUpcaseTable(): ByteArray {
        val out = ByteArrayOutputStream(6000)
        fun writeU16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        var cp = 0
        while (cp <= 0xFFFF) {
            val upper = if (cp == 0xFFFF) 0xFFFF else cp.toChar().uppercaseChar().code
            // Keep single-codepoint BMP uppercase mapping and avoid literal 0xFFFF marker collision
            if (upper != cp && upper != 0xFFFF && cp != 0xFFFF) {
                writeU16(upper)
                cp++
            } else {
                val runStart = cp
                while (cp <= 0xFFFF) {
                    val u = if (cp == 0xFFFF) 0xFFFF else cp.toChar().uppercaseChar().code
                    if (u != cp && u != 0xFFFF && cp != 0xFFFF) break
                    cp++
                    if (cp - runStart >= 0xFFFF) break
                }
                val runLen = cp - runStart
                if (runLen >= 2) {
                    writeU16(0xFFFF)
                    writeU16(runLen)
                } else {
                    writeU16(runStart)
                }
            }
        }
        return out.toByteArray()
    }

    private fun writeExfatFat(
        driver: UsbMassStorageDriver,
        fatStartLba: Long,
        geo: ExfatGeometry
    ) {
        val chunkSectors = 128 // 64 KB
        val buf = ByteArray(chunkSectors * SECTOR_SIZE)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)

        val bitmapEnd = 2L + geo.bitmapClusters - 1L
        val upCaseEnd = geo.upCaseStartCluster + geo.upCaseClusters - 1L
        val usedEndExclusive = geo.rootStartCluster + 1L

        var sectorOffset = 0L
        while (sectorOffset < geo.fatLength) {
            val secsThis = (geo.fatLength - sectorOffset).toInt().coerceAtMost(chunkSectors)
            val lenBytes = secsThis * SECTOR_SIZE
            val firstEntry = sectorOffset * 128L
            val lastEntry = firstEntry + (secsThis * 128L)

            Arrays.fill(buf, 0, lenBytes, 0.toByte())
            if (firstEntry < usedEndExclusive) {
                for (entry in firstEntry until lastEntry.coerceAtMost(usedEndExclusive)) {
                    val idx = ((entry - firstEntry) * 4L).toInt()
                    val value = when {
                        entry == 0L -> 0xFFFFFFF8.toInt()
                        entry == 1L -> 0xFFFFFFFF.toInt()
                        entry == bitmapEnd -> 0xFFFFFFFF.toInt()
                        entry == upCaseEnd -> 0xFFFFFFFF.toInt()
                        entry == geo.rootStartCluster -> 0xFFFFFFFF.toInt()
                        else -> (entry + 1L).toInt()
                    }
                    bb.putInt(idx, value)
                }
            }
            driver.writeBlocks(fatStartLba + sectorOffset, buf, lenBytes)
            sectorOffset += secsThis
        }
    }

    private fun writeExfatAllocationBitmap(
        driver: UsbMassStorageDriver,
        bitmapStartLba: Long,
        geo: ExfatGeometry,
        clusterBytes: Int
    ) {
        val totalBitmapAreaBytes = geo.bitmapClusters.toLong() * clusterBytes.toLong()
        val chunkBytes = (64 * 1024).coerceAtMost(totalBitmapAreaBytes.toInt().coerceAtLeast(SECTOR_SIZE))
        val alignedChunk = ((chunkBytes / SECTOR_SIZE).coerceAtLeast(1)) * SECTOR_SIZE
        val buf = ByteArray(alignedChunk)

        var offsetBytes = 0L
        var currentLba = bitmapStartLba
        while (offsetBytes < totalBitmapAreaBytes) {
            val len = (totalBitmapAreaBytes - offsetBytes).coerceAtMost(alignedChunk.toLong()).toInt()
            Arrays.fill(buf, 0, len, 0.toByte())
            if (offsetBytes == 0L) {
                // Mark system clusters (0..totalSystemClusters-1, corresponding to cluster 2..rootStartCluster)
                for (bit in 0 until geo.totalSystemClusters) {
                    val byteIdx = bit / 8
                    val bitMask = 1 shl (bit % 8)
                    if (byteIdx < len) {
                        buf[byteIdx] = (buf[byteIdx].toInt() or bitMask).toByte()
                    }
                }
            }
            driver.writeBlocks(currentLba, buf, len)
            offsetBytes += len.toLong()
            currentLba += (len / SECTOR_SIZE).toLong()
        }
    }

    private fun buildExfatRootDirectory(
        clusterBytes: Int,
        label: String,
        bitmapBytes: Long,
        upCaseStartCluster: Long,
        upCaseBytesLength: Long,
        upCaseChecksum: Int
    ): ByteArray {
        val root = ByteArray(clusterBytes)
        val bb = ByteBuffer.wrap(root).order(ByteOrder.LITTLE_ENDIAN)

        // Entry 0 (offset 0): Volume Label (0x83)
        val labelSafe = label.take(11)
        root[0] = 0x83.toByte()
        root[1] = labelSafe.length.toByte()
        if (labelSafe.isNotEmpty()) {
            val utf16 = labelSafe.toByteArray(Charsets.UTF_16LE)
            System.arraycopy(utf16, 0, root, 2, utf16.size.coerceAtMost(22))
        }

        // Entry 1 (offset 32): Allocation Bitmap (0x81)
        root[32] = 0x81.toByte()
        root[33] = 0 // BitmapFlags: First allocation bitmap
        bb.putInt(32 + 20, 2) // FirstCluster
        bb.putLong(32 + 24, bitmapBytes) // DataLength

        // Entry 2 (offset 64): Up-case Table (0x82)
        root[64] = 0x82.toByte()
        bb.putInt(64 + 4, upCaseChecksum) // TableChecksum
        bb.putInt(64 + 20, upCaseStartCluster.toInt()) // FirstCluster
        bb.putLong(64 + 24, upCaseBytesLength) // DataLength

        return root
    }

    // -------------------------------------------------------------------------
    // NTFS 3.1 Formatting (via NtfsCore)
    // -------------------------------------------------------------------------

    private suspend fun formatNtfs(
        driver: UsbMassStorageDriver,
        totalBlocks: Long,
        scheme: PartitionSchemeOption,
        labelClean: String,
        clusterSize: FormatClusterSize,
        startMs: Long,
        onProgress: (Float, String) -> Unit
    ): Pair<Int, Long> {
        if (scheme == PartitionSchemeOption.MBR && totalBlocks > 0xFFFFFFFFL) {
            throw IOException("2 TB üzeri diskler MBR bölüm düzenini desteklemez. Lütfen GPT seçin.")
        }
        val usableEndExclusive = if (scheme == PartitionSchemeOption.GPT) {
            totalBlocks - 34L
        } else {
            totalBlocks
        }
        val clusterBytes = chooseNtfsClusterBytes(clusterSize.bytes)
        val spc = clusterBytes / SECTOR_SIZE
        val rawSectors = usableEndExclusive - PART_START_LBA
        val partSectors = (rawSectors / spc.toLong()) * spc.toLong()
        val partEndLba = PART_START_LBA + partSectors - 1L
        if (partSectors < 65536L) {
            throw IOException("USB kapasitesi NTFS için çok küçük (en az ~32 MB gerekli).")
        }
        val totalClusters = (partSectors - 1L) / spc.toLong() // reserve final sector for backup boot sector
        if (totalClusters < 2048L) {
            throw IOException("USB kapasitesi NTFS küme düzeni için yetersiz.")
        }

        fun clustersFor(bytes: Long): Long = ((bytes + clusterBytes - 1L) / clusterBytes).coerceAtLeast(1L)
        fun allocBytes(bytes: Long): Long = clustersFor(bytes) * clusterBytes.toLong()

        val upCaseBytes = NtfsCore.buildUpCaseTable()
        val attrDefBytes = NtfsCore.buildAttrDefTable()
        val securePayload = NtfsCore.buildSecurePayload(clusterBytes)
        val fileTime = NtfsCore.currentFileTime()

        val mftTotalBytes = NtfsCore.SYSTEM_RECORDS_COUNT * NtfsCore.MFT_RECORD_SIZE
        val mftAllocatedBytes = allocBytes(mftTotalBytes)
        val mftMirrBytes = 4L * NtfsCore.MFT_RECORD_SIZE
        val logFileBytes = 2L * 1024L * 1024L // 2 MiB clean uninitialized $LogFile
        val bitmapTotalBytes = (totalClusters + 7L) / 8L

        val rootSysItems = NtfsCore.buildRootSystemDirItems(
            fileTime = fileTime,
            mftBytes = mftTotalBytes,
            mftMirrBytes = mftMirrBytes,
            logFileBytes = logFileBytes,
            attrDefBytes = attrDefBytes.size.toLong(),
            bitmapBytes = bitmapTotalBytes,
            upCaseBytes = upCaseBytes.size.toLong(),
            clusterBytes = clusterBytes,
            mftAllocatedBytes = mftAllocatedBytes
        )
        val rootIndex = NtfsCore.buildDirectoryIndex(rootSysItems, clusterBytes, upCaseBytes)

        // Sequential LCN allocation inside the NTFS partition
        var cursorLcn = 0L
        val bootClusters = clustersFor(8192L); cursorLcn += bootClusters
        val mftMirrStartLcn = cursorLcn; cursorLcn += clustersFor(mftMirrBytes)
        val mftStartLcn = cursorLcn; cursorLcn += clustersFor(mftAllocatedBytes)
        val logFileStartLcn = cursorLcn; cursorLcn += clustersFor(logFileBytes)
        val attrDefStartLcn = cursorLcn; cursorLcn += clustersFor(attrDefBytes.size.toLong())
        val bitmapStartLcn = cursorLcn; cursorLcn += clustersFor(bitmapTotalBytes)
        val secureStartLcn = cursorLcn; cursorLcn += clustersFor(securePayload.sdsBytes.size.toLong())
        val upCaseStartLcn = cursorLcn; cursorLcn += clustersFor(upCaseBytes.size.toLong())
        val rootIndxStartLcn = if (rootIndex.indxBlocks.isNotEmpty()) {
            cursorLcn.also { cursorLcn += clustersFor(rootIndex.indxBlocks.size.toLong()) }
        } else {
            0L
        }
        val usedClustersEnd = cursorLcn

        // MFT record bitmap (records 0..11 in use, 12..23 free)
        val mftBitmap = ByteArray(8)
        mftBitmap[0] = 0xFF.toByte() // 0..7
        mftBitmap[1] = 0x0F.toByte() // 8..11

        val layout = NtfsCore.SystemVolumeLayout(
            clusterBytes = clusterBytes,
            totalVolumeClusters = totalClusters,
            mftStartLcn = mftStartLcn,
            mftTotalBytes = mftTotalBytes,
            mftAllocatedBytes = mftAllocatedBytes,
            mftBitmapBytes = mftBitmap,
            mftMirrStartLcn = mftMirrStartLcn,
            logFileStartLcn = logFileStartLcn,
            logFileBytes = logFileBytes,
            attrDefStartLcn = attrDefStartLcn,
            attrDefBytes = attrDefBytes,
            bitmapStartLcn = bitmapStartLcn,
            bitmapTotalBytes = bitmapTotalBytes,
            badClusStartLcn = 0L,
            secureStartLcn = secureStartLcn,
            securePayload = securePayload,
            upCaseStartLcn = upCaseStartLcn,
            upCaseBytes = upCaseBytes,
            rootIndex = rootIndex,
            rootIndxStartLcn = rootIndxStartLcn,
            volumeLabel = labelClean,
            fileTime = fileTime
        )
        val systemMft = NtfsCore.buildSystemMftRecords(layout)
        val volumeSerial = System.currentTimeMillis() xor (partSectors shl 16)
        val (vbr, bootArea) = NtfsCore.buildBootArea(
            partStartLba = PART_START_LBA,
            partSectors = partSectors,
            sectorsPerCluster = spc,
            mftStartLcn = mftStartLcn,
            mftMirrStartLcn = mftMirrStartLcn,
            volumeSerial = volumeSerial,
            clusterBytes = clusterBytes
        )

        onProgress(0.15f, "Bölüm tablosu (${scheme.label}) yazılıyor…")
        currentCoroutineContext().ensureActive()
        if (scheme == PartitionSchemeOption.GPT) {
            Fat32UsbWriter.writeGptTables(
                driver = driver,
                totalBlocks = totalBlocks,
                partStartLba = PART_START_LBA,
                partEndLba = partEndLba,
                partName = labelClean
            )
        } else {
            Fat32UsbWriter.writeMbrTable(
                driver = driver,
                startLba = PART_START_LBA,
                sectors = partSectors,
                partitionType = 0x07 // NTFS / HPFS / exFAT
            )
        }

        fun lcnToLba(lcn: Long): Long = PART_START_LBA + lcn * spc.toLong()
        fun padToCluster(data: ByteArray): ByteArray {
            val alloc = allocBytes(data.size.toLong()).toInt()
            return if (data.size == alloc) data else data.copyOf(alloc)
        }

        onProgress(0.28f, "NTFS önyükleme sektörleri yazılıyor…")
        writeAlignedChunked(driver, PART_START_LBA, bootArea)
        // Backup boot sector at the very last sector of the partition
        driver.writeBlocks(PART_START_LBA + partSectors - 1L, vbr, SECTOR_SIZE)

        onProgress(0.40f, "\$MFT ve \$MFTMirr yazılıyor…")
        val mirrPadded = padToCluster(systemMft.copyOfRange(0, mftMirrBytes.toInt()))
        writeAlignedChunked(driver, lcnToLba(mftMirrStartLcn), mirrPadded)
        writeAlignedChunked(driver, lcnToLba(mftStartLcn), padToCluster(systemMft))

        onProgress(0.55f, "\$LogFile başlatılıyor…")
        currentCoroutineContext().ensureActive()
        writeFilledClusters(driver, lcnToLba(logFileStartLcn), allocBytes(logFileBytes), 0xFF.toByte())

        onProgress(0.68f, "\$AttrDef ve \$Bitmap yazılıyor…")
        writeAlignedChunked(driver, lcnToLba(attrDefStartLcn), padToCluster(attrDefBytes))
        writeNtfsClusterBitmap(driver, lcnToLba(bitmapStartLcn), allocBytes(bitmapTotalBytes), usedClustersEnd, totalClusters)

        onProgress(0.82f, "\$Secure ve \$UpCase yazılıyor…")
        writeAlignedChunked(driver, lcnToLba(secureStartLcn), padToCluster(securePayload.sdsBytes))
        writeAlignedChunked(driver, lcnToLba(upCaseStartLcn), padToCluster(upCaseBytes))
        if (rootIndex.indxBlocks.isNotEmpty()) {
            writeAlignedChunked(driver, lcnToLba(rootIndxStartLcn), padToCluster(rootIndex.indxBlocks))
        }

        onProgress(0.95f, "Önbellek diske yazılıyor…")
        driver.syncCache()
        val dur = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        return clusterBytes to dur
    }

    internal fun chooseNtfsClusterBytes(preferredBytes: Int?): Int {
        if (preferredBytes == null) return 4096 // Rufus default: 4096 bytes
        return when {
            preferredBytes <= 4096 -> 4096
            preferredBytes <= 8192 -> 8192
            preferredBytes <= 16384 -> 16384
            preferredBytes <= 32768 -> 32768
            else -> 65536
        }
    }

    private fun writeFilledClusters(
        driver: UsbMassStorageDriver,
        startLba: Long,
        totalBytes: Long,
        fillByte: Byte
    ) {
        val chunkBytes = 64 * 1024
        val buf = ByteArray(chunkBytes)
        Arrays.fill(buf, fillByte)
        var rem = totalBytes
        var lba = startLba
        while (rem > 0L) {
            val len = rem.coerceAtMost(chunkBytes.toLong()).toInt()
            driver.writeBlocks(lba, buf, len)
            rem -= len.toLong()
            lba += (len / SECTOR_SIZE).toLong()
        }
    }

    private fun writeNtfsClusterBitmap(
        driver: UsbMassStorageDriver,
        startLba: Long,
        allocatedBytes: Long,
        usedClustersEnd: Long,
        totalClusters: Long
    ) {
        val chunkBytes = 64 * 1024
        val buf = ByteArray(chunkBytes)
        var byteOffset = 0L
        var lba = startLba
        while (byteOffset < allocatedBytes) {
            val len = (allocatedBytes - byteOffset).coerceAtMost(chunkBytes.toLong()).toInt()
            NtfsCore.fillClusterBitmapChunk(buf, byteOffset, len, usedClustersEnd, totalClusters)
            driver.writeBlocks(lba, buf, len)
            byteOffset += len.toLong()
            lba += (len / SECTOR_SIZE).toLong()
        }
    }

    private fun writeAlignedChunked(
        driver: UsbMassStorageDriver,
        startLba: Long,
        data: ByteArray
    ) {
        val chunkBytes = 64 * 1024
        var offset = 0
        var lba = startLba
        val buf = ByteArray(chunkBytes)
        while (offset < data.size) {
            val len = (data.size - offset).coerceAtMost(chunkBytes)
            System.arraycopy(data, offset, buf, 0, len)
            driver.writeBlocks(lba, buf, len)
            offset += len
            lba += (len / SECTOR_SIZE).toLong()
        }
    }

    private fun sanitizeLabelString(raw: String): String {
        return raw.uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9_\\- ]"), "")
            .trim()
            .ifBlank { "BOOTUSB" }
            .take(11)
    }

    private fun sanitizeNtfsLabelString(raw: String): String {
        return raw.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1F]"), "")
            .trim()
            .ifBlank { "BOOTUSB" }
            .take(32)
    }
}
