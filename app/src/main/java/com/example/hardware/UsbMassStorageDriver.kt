package com.example.hardware

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.example.data.model.PartitionEntryInfo
import com.example.data.model.PartitionTableSummary
import com.example.data.model.ScsiDeviceInfo
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin USB Mass Storage Bulk-Only Transport (BOT) + SCSI Transparent Command Set driver.
 * Communicates directly with OTG USB flash drives via Android's [UsbDeviceConnection] without root.
 */
class UsbMassStorageDriver private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val endpointIn: UsbEndpoint,
    private val endpointOut: UsbEndpoint,
    val lun: Byte = 0
) : Closeable {

    private var tagCounter = 1
    @Volatile
    private var closed = false

    var blockSizeBytes: Int = 512
        private set
    var blockCount: Long = 0L
        private set

    fun probeDeviceInfo(): ScsiDeviceInfo {
        ensureReady()
        val (vendor, product, revision) = inquiry()
        val (blocks, blkSize) = readCapacity10()
        this.blockCount = blocks
        this.blockSizeBytes = blkSize
        val capacity = blocks * blkSize.toLong()
        val partitions = runCatching { inspectPartitionTable() }.getOrNull()
        return ScsiDeviceInfo(
            vendor = vendor,
            product = product,
            revision = revision,
            blockCount = blocks,
            blockSizeBytes = blkSize,
            capacityBytes = capacity,
            partitionTable = partitions
        )
    }

    fun ensureReady(maxAttempts: Int = 12) {
        var lastError: Exception? = null
        repeat(maxAttempts) { attempt ->
            try {
                if (testUnitReady()) return
                requestSense()
            } catch (e: Exception) {
                lastError = e
                runCatching { requestSense() }
                if (attempt == maxAttempts / 2) {
                    runCatching { resetMassStorage() }
                }
            }
            if (attempt < maxAttempts - 1) {
                Thread.sleep(250)
            }
        }
        if (lastError != null) {
            throw IOException("USB bellek hazır duruma geçemedi: ${lastError.message}", lastError)
        }
    }

    fun testUnitReady(): Boolean {
        val cdb = ByteArray(6) { 0 } // 0x00 TEST UNIT READY
        val status = executeScsiCommand(cdb, dirIn = true, data = null, dataLength = 0, timeoutMs = 4000)
        return status == CSW_STATUS_PASSED
    }

    fun requestSense(): ByteArray {
        val buffer = ByteArray(18)
        val cdb = ByteArray(6).apply {
            this[0] = 0x03.toByte() // REQUEST SENSE
            this[4] = buffer.size.toByte()
        }
        executeScsiCommand(cdb, dirIn = true, data = buffer, dataLength = buffer.size, timeoutMs = 4000)
        return buffer
    }

    fun inquiry(): Triple<String, String, String> {
        val buffer = ByteArray(36)
        val cdb = ByteArray(6).apply {
            this[0] = 0x12.toByte() // INQUIRY
            this[4] = buffer.size.toByte()
        }
        val status = executeScsiCommand(cdb, dirIn = true, data = buffer, dataLength = buffer.size, timeoutMs = 5000)
        if (status != CSW_STATUS_PASSED) {
            throw IOException("INQUIRY komutu başarısız oldu (status=$status)")
        }
        val vendor = String(buffer, 8, 8, Charsets.US_ASCII).trim()
        val product = String(buffer, 16, 16, Charsets.US_ASCII).trim()
        val revision = String(buffer, 32, 4, Charsets.US_ASCII).trim()
        return Triple(vendor, product, revision)
    }

    fun readCapacity10(): Pair<Long, Int> {
        val buffer = ByteArray(8)
        val cdb = ByteArray(10).apply {
            this[0] = 0x25.toByte() // READ CAPACITY (10)
        }
        val status = executeScsiCommand(cdb, dirIn = true, data = buffer, dataLength = buffer.size, timeoutMs = 5000)
        if (status != CSW_STATUS_PASSED) {
            requestSense()
            throw IOException("READ CAPACITY(10) komutu başarısız oldu (status=$status)")
        }
        val bb = ByteBuffer.wrap(buffer).order(ByteOrder.BIG_ENDIAN)
        val lastLba = bb.int.toLong() and 0xFFFFFFFFL
        val blkLen = bb.int
        if (blkLen <= 0 || blkLen > 65536) {
            throw IOException("Geçersiz blok boyutu bildirildi: $blkLen bayt")
        }
        if (lastLba == 0xFFFFFFFFL) {
            return readCapacity16()
        }
        blockCount = lastLba + 1L
        blockSizeBytes = blkLen
        return blockCount to blockSizeBytes
    }

    private fun readCapacity16(): Pair<Long, Int> {
        val buffer = ByteArray(32)
        val cdb = ByteArray(16).apply {
            this[0] = 0x9E.toByte() // SERVICE ACTION IN (16)
            this[1] = 0x10.toByte() // READ CAPACITY (16)
            this[13] = buffer.size.toByte()
        }
        val status = executeScsiCommand(cdb, dirIn = true, data = buffer, dataLength = buffer.size, timeoutMs = 5000)
        if (status != CSW_STATUS_PASSED) {
            requestSense()
            throw IOException("READ CAPACITY(16) komutu başarısız oldu (status=$status)")
        }
        val bb = ByteBuffer.wrap(buffer).order(ByteOrder.BIG_ENDIAN)
        val lastLba = bb.getLong(0)
        val blkLen = bb.getInt(8)
        if (lastLba < 0L || blkLen <= 0 || blkLen > 65536) {
            throw IOException("Geçersiz >2TB kapasite yanıtı ($lastLba, ${blkLen}B)")
        }
        blockCount = lastLba + 1L
        blockSizeBytes = blkLen
        return blockCount to blockSizeBytes
    }

    fun readBlocks(startLba: Long, numBlocks: Int, outBuffer: ByteArray, offset: Int = 0): Int {
        require(numBlocks >= 1) { "Geçersiz blok sayısı: $numBlocks" }
        val totalLen = numBlocks * blockSizeBytes
        require(offset + totalLen <= outBuffer.size) { "Çıkış tamponu yetersiz" }
        var doneBlocks = 0
        while (doneBlocks < numBlocks) {
            val chunkBlocks = (numBlocks - doneBlocks).coerceAtMost(MAX_SCSI_BLOCKS_PER_IO)
            val chunkLen = chunkBlocks * blockSizeBytes
            val chunkLba = startLba + doneBlocks.toLong()
            val chunkBuf = ByteArray(chunkLen)
            val use16 = chunkLba > 0xFFFFFFFFL || (chunkLba + chunkBlocks) > 0xFFFFFFFFL
            val cdb = if (use16) {
                ByteArray(16).also { raw ->
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
                    bb.put(0x88.toByte()) // READ (16)
                    bb.put(0)
                    bb.putLong(chunkLba)
                    bb.putInt(chunkBlocks)
                    bb.putShort(0)
                }
            } else {
                ByteArray(10).also { raw ->
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
                    bb.put(0x28.toByte()) // READ (10)
                    bb.put(0)
                    bb.putInt(chunkLba.toInt())
                    bb.put(0)
                    bb.putShort(chunkBlocks.toShort())
                    bb.put(0)
                }
            }
            val status = executeScsiCommand(cdb, dirIn = true, data = chunkBuf, dataLength = chunkLen, timeoutMs = 15000)
            if (status != CSW_STATUS_PASSED) {
                val sense = runCatching { requestSense() }.getOrNull()
                val senseKey = sense?.getOrNull(2)?.toInt()?.and(0x0F) ?: -1
                throw IOException("Sektör okuma hatası (LBA=$chunkLba, status=$status, sense=$senseKey)")
            }
            System.arraycopy(chunkBuf, 0, outBuffer, offset + doneBlocks * blockSizeBytes, chunkLen)
            doneBlocks += chunkBlocks
        }
        return totalLen
    }

    fun writeBlocks(startLba: Long, data: ByteArray, length: Int = data.size) {
        require(length % blockSizeBytes == 0) { "Yazma uzunluğu blok boyutunun ($blockSizeBytes) katı olmalı" }
        val numBlocks = length / blockSizeBytes
        require(numBlocks >= 1) { "Geçersiz blok sayısı: $numBlocks" }
        var doneBlocks = 0
        while (doneBlocks < numBlocks) {
            val chunkBlocks = (numBlocks - doneBlocks).coerceAtMost(MAX_SCSI_BLOCKS_PER_IO)
            val chunkLen = chunkBlocks * blockSizeBytes
            val chunkLba = startLba + doneBlocks.toLong()
            val chunkOffset = doneBlocks * blockSizeBytes
            val chunkData = if (chunkOffset == 0 && chunkLen == data.size) {
                data
            } else {
                data.copyOfRange(chunkOffset, chunkOffset + chunkLen)
            }
            val use16 = chunkLba > 0xFFFFFFFFL || (chunkLba + chunkBlocks) > 0xFFFFFFFFL
            val cdb = if (use16) {
                ByteArray(16).also { raw ->
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
                    bb.put(0x8A.toByte()) // WRITE (16)
                    bb.put(0)
                    bb.putLong(chunkLba)
                    bb.putInt(chunkBlocks)
                    bb.putShort(0)
                }
            } else {
                ByteArray(10).also { raw ->
                    val bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
                    bb.put(0x2A.toByte()) // WRITE (10)
                    bb.put(0)
                    bb.putInt(chunkLba.toInt())
                    bb.put(0)
                    bb.putShort(chunkBlocks.toShort())
                    bb.put(0)
                }
            }
            var attempt = 0
            while (true) {
                val status = executeScsiCommand(cdb, dirIn = false, data = chunkData, dataLength = chunkLen, timeoutMs = 45000)
                if (status == CSW_STATUS_PASSED) break
                val sense = runCatching { requestSense() }.getOrNull()
                val senseKey = sense?.getOrNull(2)?.toInt()?.and(0x0F) ?: -1
                val asc = sense?.getOrNull(12)?.toInt()?.and(0xFF) ?: -1
                if ((senseKey == 0x06 || senseKey == 0x02) && attempt < 2) {
                    attempt++
                    Thread.sleep(250L * attempt)
                    continue
                }
                throw IOException("Sektör yazma hatası (LBA=$chunkLba, status=$status, sense=$senseKey, asc=0x${asc.toString(16)})")
            }
            doneBlocks += chunkBlocks
        }
    }

    fun syncCache() {
        val cdb = ByteArray(10).apply {
            this[0] = 0x35.toByte() // SYNCHRONIZE CACHE (10)
        }
        runCatching {
            executeScsiCommand(cdb, dirIn = false, data = null, dataLength = 0, timeoutMs = 15000)
        }
    }

    /**
     * Safely flushes write cache, unlocks media removal, and issues SCSI START STOP UNIT (LoEj=1, Start=0).
     * Returns true if the drive acknowledged the eject/stop command.
     */
    fun ejectMedia(): Boolean {
        syncCache()
        val unlockCdb = ByteArray(6).apply {
            this[0] = 0x1E.toByte() // PREVENT ALLOW MEDIUM REMOVAL
            this[4] = 0x00          // Allow removal
        }
        runCatching {
            executeScsiCommand(unlockCdb, dirIn = false, data = null, dataLength = 0, timeoutMs = 5000)
        }
        val ejectCdb = ByteArray(6).apply {
            this[0] = 0x1B.toByte() // START STOP UNIT
            this[4] = 0x02          // LoEj = 1, Start = 0 (stop & eject)
        }
        return runCatching {
            executeScsiCommand(ejectCdb, dirIn = false, data = null, dataLength = 0, timeoutMs = 8000) == CSW_STATUS_PASSED
        }.getOrDefault(false)
    }

    fun inspectPartitionTable(): PartitionTableSummary {
        val mbrSector = ByteArray(blockSizeBytes)
        readBlocks(0L, 1, mbrSector)
        val allZero = mbrSector.all { it == 0.toByte() }
        if (allZero) {
            return PartitionTableSummary(
                scheme = "EMPTY",
                bootSignatureValid = false,
                rawDescription = "İlk sektör boş (sıfırlanmış veya biçimlendirilmemiş)."
            )
        }
        val sigValid = mbrSector.size >= 512 &&
            (mbrSector[510].toInt() and 0xFF) == 0x55 &&
            (mbrSector[511].toInt() and 0xFF) == 0xAA

        if (!sigValid) {
            return PartitionTableSummary(
                scheme = "UNKNOWN",
                bootSignatureValid = false,
                rawDescription = "Standart MBR/GPT önyükleme imzası (0x55AA) bulunamadı (Superfloppy / ham dosya sistemi olabilir)."
            )
        }

        val entries = mutableListOf<PartitionEntryInfo>()
        var isProtectiveGpt = false
        for (i in 0 until 4) {
            val off = 446 + i * 16
            val status = mbrSector[off].toInt() and 0xFF
            val type = mbrSector[off + 4].toInt() and 0xFF
            if (type == 0x00) continue
            if (type == 0xEE) isProtectiveGpt = true
            val lbaBb = ByteBuffer.wrap(mbrSector, off + 8, 8).order(ByteOrder.LITTLE_ENDIAN)
            val startLba = lbaBb.int.toLong() and 0xFFFFFFFFL
            val numSectors = lbaBb.int.toLong() and 0xFFFFFFFFL
            entries.add(
                PartitionEntryInfo(
                    index = i + 1,
                    typeLabel = mbrTypeLabel(type),
                    startLba = startLba,
                    sizeBytes = numSectors * blockSizeBytes.toLong(),
                    bootable = status == 0x80
                )
            )
        }

        if (isProtectiveGpt && blockCount > 2L) {
            val gptHeader = ByteArray(blockSizeBytes)
            readBlocks(1L, 1, gptHeader)
            val magic = String(gptHeader, 0, 8, Charsets.US_ASCII)
            if (magic == "EFI PART") {
                val gptEntries = parseGptEntries(gptHeader)
                return PartitionTableSummary(
                    scheme = "GPT",
                    bootSignatureValid = true,
                    rawDescription = "GPT (GUID Bölüm Tablosu) — ${gptEntries.size} aktif bölüm algılandı.",
                    entries = gptEntries
                )
            }
        }

        return PartitionTableSummary(
            scheme = "MBR",
            bootSignatureValid = true,
            rawDescription = if (entries.isEmpty()) {
                "MBR imzası geçerli ancak tanımlı bölüm yok."
            } else {
                "MBR (Master Boot Record) — ${entries.size} bölüm algılandı."
            },
            entries = entries
        )
    }

    private fun parseGptEntries(gptHeader: ByteArray): List<PartitionEntryInfo> {
        val bb = ByteBuffer.wrap(gptHeader).order(ByteOrder.LITTLE_ENDIAN)
        val entryLba = bb.getLong(72)
        val numEntries = bb.getInt(80).coerceIn(0, 128)
        val entrySize = bb.getInt(84)
        if (entrySize < 128 || numEntries == 0 || entryLba < 2L) return emptyList()

        val readCount = 4.coerceAtMost(((numEntries * entrySize) + blockSizeBytes - 1) / blockSizeBytes)
        val buf = ByteArray(readCount * blockSizeBytes)
        runCatching { readBlocks(entryLba, readCount, buf) }.getOrElse { return emptyList() }

        val list = mutableListOf<PartitionEntryInfo>()
        var idx = 1
        for (i in 0 until numEntries) {
            val off = i * entrySize
            if (off + 128 > buf.size) break
            var emptyGuid = true
            for (g in 0 until 16) {
                if (buf[off + g] != 0.toByte()) {
                    emptyGuid = false
                    break
                }
            }
            if (emptyGuid) continue
            val eBb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val firstLba = eBb.getLong(off + 32)
            val lastLba = eBb.getLong(off + 40)
            val nameBytes = ByteArray(72)
            System.arraycopy(buf, off + 56, nameBytes, 0, 72)
            val partName = String(nameBytes, Charsets.UTF_16LE).trimEnd('\u0000').trim()
            val sectors = (lastLba - firstLba + 1L).coerceAtLeast(0L)
            list.add(
                PartitionEntryInfo(
                    index = idx++,
                    typeLabel = partName.ifBlank { "GPT Bölümü" },
                    startLba = firstLba,
                    sizeBytes = sectors * blockSizeBytes.toLong(),
                    bootable = partName.contains("EFI", ignoreCase = true)
                )
            )
            if (list.size >= 8) break
        }
        return list
    }

    fun wipeFirstMegabyte(onProgress: (Float) -> Unit = {}) {
        val totalBytes = 1024 * 1024
        val chunkBytes = 64 * 1024
        val zeros = ByteArray(chunkBytes)
        var written = 0
        while (written < totalBytes) {
            val lba = (written / blockSizeBytes).toLong()
            writeBlocks(lba, zeros, chunkBytes)
            written += chunkBytes
            onProgress(written.toFloat() / totalBytes.toFloat())
        }
    }

    private fun executeScsiCommand(
        cdb: ByteArray,
        dirIn: Boolean,
        data: ByteArray?,
        dataLength: Int,
        timeoutMs: Int
    ): Int {
        if (closed) throw IOException("USB bağlantısı kapatıldı")
        val tag = tagCounter++
        val cbw = ByteArray(31)
        val cbwBuf = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        cbwBuf.putInt(CBW_SIGNATURE)
        cbwBuf.putInt(tag)
        cbwBuf.putInt(dataLength)
        cbwBuf.put(if (dirIn) 0x80.toByte() else 0x00.toByte())
        cbwBuf.put(lun)
        cbwBuf.put(cdb.size.toByte())
        System.arraycopy(cdb, 0, cbw, 15, cdb.size.coerceAtMost(16))

        val cbwSent = connection.bulkTransfer(endpointOut, cbw, cbw.size, timeoutMs)
        if (cbwSent != cbw.size) {
            throw IOException("CBW gönderilemedi (gönderilen=$cbwSent)")
        }

        if (dataLength > 0 && data != null) {
            val ep = if (dirIn) endpointIn else endpointOut
            var transferredTotal = 0
            var zeroRetries = 0
            while (transferredTotal < dataLength) {
                val remaining = dataLength - transferredTotal
                val chunk = remaining.coerceAtMost(MAX_BULK_TRANSFER)
                val res = if (transferredTotal == 0) {
                    connection.bulkTransfer(ep, data, chunk, timeoutMs)
                } else {
                    connection.bulkTransfer(ep, data, transferredTotal, chunk, timeoutMs)
                }
                if (res < 0) {
                    clearEndpointHalt(ep)
                    // Do NOT silently ignore a failed transfer — abort to avoid corrupting files on USB
                    throw IOException("USB veri aktarımı kesildi (${if (dirIn) "okuma" else "yazma"}, $transferredTotal/$dataLength bayt)")
                }
                if (res == 0) {
                    zeroRetries++
                    if (zeroRetries > 3) {
                        throw IOException("USB aygıtı veri aktarımını tamamlamadı ($transferredTotal/$dataLength bayt)")
                    }
                    Thread.sleep(50L)
                    continue
                }
                zeroRetries = 0
                transferredTotal += res
            }
            if (transferredTotal != dataLength) {
                throw IOException("Eksik USB aktarımı ($transferredTotal/$dataLength bayt)")
            }
        }

        val csw = ByteArray(13)
        var cswRead = connection.bulkTransfer(endpointIn, csw, csw.size, timeoutMs)
        if (cswRead < 0) {
            clearEndpointHalt(endpointIn)
            cswRead = connection.bulkTransfer(endpointIn, csw, csw.size, timeoutMs)
        }
        if (cswRead != 13) {
            throw IOException("CSW yanıtı alınamadı (okunan=$cswRead)")
        }
        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val sig = cswBuf.int
        val respTag = cswBuf.int
        val residue = cswBuf.int
        val status = cswBuf.get().toInt() and 0xFF
        if (sig != CSW_SIGNATURE || respTag != tag) {
            resetMassStorage()
            throw IOException("Geçersiz CSW imzası/etiketi (sig=0x${sig.toString(16)}, residue=$residue)")
        }
        if (dataLength > 0 && residue != 0 && status == CSW_STATUS_PASSED) {
            // Only enforce strictly for READ(10)/WRITE(10)/READ(16)/WRITE(16) block transfers
            val op = cdb[0].toInt() and 0xFF
            if (op == 0x28 || op == 0x2A || op == 0x88 || op == 0x8A) {
                throw IOException("Eksik SCSI sektör aktarımı tespit edildi (residue=$residue bayt, opcode=0x${op.toString(16)})")
            }
        }
        return status
    }

    private fun clearEndpointHalt(endpoint: UsbEndpoint) {
        connection.controlTransfer(
            0x02, // USB_RECIP_ENDPOINT | HOST_TO_DEVICE | STANDARD
            0x01, // CLEAR_FEATURE
            0x00, // ENDPOINT_HALT
            endpoint.address,
            null,
            0,
            2000
        )
    }

    private fun resetMassStorage() {
        connection.controlTransfer(
            0x21, // Class | Interface | Host-to-device
            0xFF, // Bulk-Only Mass Storage Reset
            0,
            usbInterface.id,
            null,
            0,
            3000
        )
        clearEndpointHalt(endpointIn)
        clearEndpointHalt(endpointOut)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
    }

    companion object {
        private const val CBW_SIGNATURE = 0x43425355
        private const val CSW_SIGNATURE = 0x53425355
        private const val CSW_STATUS_PASSED = 0
        private const val MAX_BULK_TRANSFER = 16 * 1024 // Safe cross-device USB bulk chunk size
        private const val MAX_SCSI_BLOCKS_PER_IO = 128 // 64 KB max per SCSI READ/WRITE to prevent OTG hangs

        private fun mbrTypeLabel(type: Int): String = when (type) {
            0x07 -> "NTFS / exFAT"
            0x0B, 0x0C -> "FAT32"
            0x0E -> "FAT16 LBA"
            0x04, 0x06 -> "FAT16"
            0x01 -> "FAT12"
            0x82 -> "Linux Swap"
            0x83 -> "Linux"
            0xEF -> "EFI System"
            0xEE -> "GPT Protective"
            else -> "Tip 0x${type.toString(16).uppercase()}"
        }

        fun open(usbManager: UsbManager, device: UsbDevice): UsbMassStorageDriver {
            var matchedInterface: UsbInterface? = null
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null

            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                val isMsc = intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
                if (!isMsc) continue
                var foundIn: UsbEndpoint? = null
                var foundOut: UsbEndpoint? = null
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && foundIn == null) {
                            foundIn = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && foundOut == null) {
                            foundOut = ep
                        }
                    }
                }
                if (foundIn != null && foundOut != null) {
                    matchedInterface = intf
                    epIn = foundIn
                    epOut = foundOut
                    break
                }
            }

            if (matchedInterface == null || epIn == null || epOut == null) {
                throw IOException("USB bellek üzerinde uyumlu Bulk-Only Mass Storage arayüzü bulunamadı.")
            }

            val connection = usbManager.openDevice(device)
                ?: throw IOException("USB aygıt bağlantısı açılamadı. Önce USB izni verildiğinden emin olun.")

            if (!connection.claimInterface(matchedInterface, true)) {
                connection.close()
                throw IOException("USB depolama arayüzü kilitlenemedi (sistem tarafından kullanılıyor olabilir).")
            }

            return UsbMassStorageDriver(connection, matchedInterface, epIn, epOut)
        }
    }
}
