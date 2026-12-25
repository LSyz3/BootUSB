package com.example.iso

import com.example.hardware.UsbMassStorageDriver
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32

/**
 * Pure-Kotlin MBR/GPT partition table and FAT32 formatting primitives shared by
 * [com.example.hardware.UsbFormatter] and unit tests.
 */
object Fat32UsbWriter {

    private const val SECTOR_SIZE = 512
    private const val RESERVED_SECTORS = 32
    private const val NUM_FATS = 2
    private const val EOC = 0x0FFFFFFF
    const val BASIC_DATA_GUID = "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"

    data class MbrPartitionSpec(
        val startLba: Long,
        val sectors: Long,
        val partitionType: Int,
        val bootable: Boolean = false
    )

    data class GptPartitionSpec(
        val startLba: Long,
        val endLba: Long,
        val name: String,
        val typeGuid: String = BASIC_DATA_GUID,
        val attributes: Long = 0L
    )

    data class GptLayout(
        val protectiveMbr: ByteArray,
        val primaryHeader: ByteArray,
        val entries: ByteArray,
        val backupHeader: ByteArray
    )

    // -------------------------------------------------------------------------
    // FAT32 Geometry, Boot Sector, FSInfo, FAT Tables
    // -------------------------------------------------------------------------

    internal fun computeFat32Geometry(partSectors: Long, preferredClusterBytes: Int? = null): Triple<Int, Long, Long> {
        val allCandidates = listOf(64, 32, 16, 8, 4, 2, 1)
        val candidates = if (preferredClusterBytes != null && preferredClusterBytes >= 512) {
            val prefSpc = (preferredClusterBytes / SECTOR_SIZE).coerceIn(1, 64)
            listOf(prefSpc) + allCandidates.filter { it < prefSpc }
        } else {
            allCandidates
        }
        for (spc in candidates) {
            // Iterative fixed-point for fatSize
            var fatSize = 1L
            repeat(5) {
                val dataSectors = partSectors - RESERVED_SECTORS - (NUM_FATS * fatSize)
                val clusters = dataSectors / spc
                fatSize = ((clusters + 2L) * 4L + SECTOR_SIZE - 1L) / SECTOR_SIZE
            }
            val dataSectors = partSectors - RESERVED_SECTORS - (NUM_FATS * fatSize)
            val clusters = dataSectors / spc
            if (clusters >= 65528L && clusters < 0x0FFFFFF0L) {
                return Triple(spc, fatSize, clusters)
            }
        }
        throw IOException("USB bellek FAT32 küme hesabı için uygun boyutta değil.")
    }

    internal fun buildFat32BootSector(
        partStartLba: Long,
        partSectors: Long,
        spc: Int,
        fatSize: Long,
        rootCluster: Long,
        volumeLabel11: ByteArray
    ): ByteArray {
        val vbr = ByteArray(SECTOR_SIZE)
        val bb = ByteBuffer.wrap(vbr).order(ByteOrder.LITTLE_ENDIAN)
        // Jump instruction + OEM name
        vbr[0] = 0xEB.toByte()
        vbr[1] = 0x58.toByte()
        vbr[2] = 0x90.toByte()
        System.arraycopy("MSDOS5.0".toByteArray(Charsets.US_ASCII), 0, vbr, 3, 8)
        bb.putShort(11, SECTOR_SIZE.toShort())
        vbr[13] = spc.toByte()
        bb.putShort(14, RESERVED_SECTORS.toShort())
        vbr[16] = NUM_FATS.toByte()
        bb.putShort(17, 0) // RootEntCnt (0 for FAT32)
        bb.putShort(19, 0) // TotSec16
        vbr[21] = 0xF8.toByte() // Media (fixed/removable disk)
        bb.putShort(22, 0) // FATSz16
        bb.putShort(24, 63) // SecPerTrk
        bb.putShort(26, 255) // NumHeads
        bb.putInt(28, partStartLba.toInt()) // HiddSec
        bb.putInt(32, partSectors.toInt()) // TotSec32
        bb.putInt(36, fatSize.toInt()) // FATSz32
        bb.putShort(40, 0) // ExtFlags
        bb.putShort(42, 0) // FSVer
        bb.putInt(44, rootCluster.toInt()) // RootClus
        bb.putShort(48, 1) // FSInfo
        bb.putShort(50, 6) // BkBootSec
        vbr[64] = 0x80.toByte() // DrvNum
        vbr[66] = 0x29.toByte() // BootSig
        bb.putInt(67, (System.currentTimeMillis() and 0xFFFFFFFFL).toInt()) // VolID
        System.arraycopy(volumeLabel11, 0, vbr, 71, 11)
        System.arraycopy("FAT32   ".toByteArray(Charsets.US_ASCII), 0, vbr, 82, 8)
        vbr[510] = 0x55.toByte()
        vbr[511] = 0xAA.toByte()
        return vbr
    }

    internal fun buildFsInfoSector(freeClusters: Long, nextFreeCluster: Long): ByteArray {
        val sec = ByteArray(SECTOR_SIZE)
        val bb = ByteBuffer.wrap(sec).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 0x41615252)
        bb.putInt(484, 0x61417272)
        bb.putInt(488, freeClusters.coerceAtMost(0x7FFFFFFFL).toInt())
        bb.putInt(492, nextFreeCluster.coerceAtMost(0x7FFFFFFFL).toInt())
        bb.putInt(508, 0xAA550000.toInt())
        return sec
    }

    /**
     * Builds sectors 0..2 (`boot3Sectors`) and sector 12 (`sector12`) populated with genuine
     * Windows PE/Setup FAT32 boot code from Rufus `ms-sys` while preserving BPB and FSInfo counts.
     */
    internal fun buildFat32PeBootArea(
        partStartLba: Long,
        partSectors: Long,
        spc: Int,
        fatSize: Long,
        rootCluster: Long,
        volumeLabel11: ByteArray,
        freeClusters: Long,
        nextFreeCluster: Long
    ): Pair<ByteArray, ByteArray> {
        val vbr = buildFat32BootSector(partStartLba, partSectors, spc, fatSize, rootCluster, volumeLabel11)
        val area3 = ByteArray(3 * SECTOR_SIZE)
        System.arraycopy(vbr, 0, area3, 0, SECTOR_SIZE)
        System.arraycopy(BootRecords.FAT32_BR_0X0, 0, area3, 0, BootRecords.FAT32_BR_0X0.size)
        System.arraycopy(BootRecords.FAT32_PE_0X52, 0, area3, 0x52, BootRecords.FAT32_PE_0X52.size)
        System.arraycopy(BootRecords.FAT32_PE_0X3F0, 0, area3, 0x3F0, BootRecords.FAT32_PE_0X3F0.size)

        // Restore exact FSInfo cluster counters AFTER copying FAT32_PE_0X52 (which ends at 0x3ED)
        val fsInfo = buildFsInfoSector(freeClusters, nextFreeCluster)
        System.arraycopy(fsInfo, 484, area3, SECTOR_SIZE + 484, 28)

        val sector12 = BootRecords.FAT32_PE_0X1800.copyOf(SECTOR_SIZE)
        return area3 to sector12
    }

    internal fun writeFatTables(
        driver: UsbMassStorageDriver,
        fatStartLba: Long,
        fatSizeSectors: Long,
        usedClustersEnd: Long,
        chainEnds: Set<Long>
    ) {
        val chunkSectors = 128 // 64 KB
        val chunkBytes = chunkSectors * SECTOR_SIZE
        val buf = ByteArray(chunkBytes)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)

        // First write FAT1, then FAT2 using the exact same deterministic stream
        for (fatIdx in 0 until NUM_FATS) {
            val baseLba = fatStartLba + (fatIdx * fatSizeSectors)
            var sectorOffset = 0L
            while (sectorOffset < fatSizeSectors) {
                val secsThis = (fatSizeSectors - sectorOffset).toInt().coerceAtMost(chunkSectors)
                val lenBytes = secsThis * SECTOR_SIZE
                val firstEntry = sectorOffset * 128L
                val lastEntry = firstEntry + (secsThis * 128L)

                if (firstEntry >= usedClustersEnd) {
                    // Only zeros remain in the rest of this FAT table!
                    java.util.Arrays.fill(buf, 0, lenBytes, 0.toByte())
                    driver.writeBlocks(baseLba + sectorOffset, buf, lenBytes)
                } else {
                    java.util.Arrays.fill(buf, 0, lenBytes, 0.toByte())
                    for (entry in firstEntry until lastEntry.coerceAtMost(usedClustersEnd)) {
                        val idxInBuf = ((entry - firstEntry) * 4L).toInt()
                        val value = when {
                            entry == 0L -> 0x0FFFFFF8
                            entry == 1L -> EOC
                            chainEnds.contains(entry) -> EOC
                            else -> (entry + 1L).toInt()
                        }
                        bb.putInt(idxInBuf, value)
                    }
                    driver.writeBlocks(baseLba + sectorOffset, buf, lenBytes)
                }
                sectorOffset += secsThis
            }
        }
    }

    // -------------------------------------------------------------------------
    // Partition Tables (MBR & GPT with real CRC32)
    // -------------------------------------------------------------------------

    internal fun buildMbrSector(
        primary: MbrPartitionSpec,
        secondary: MbrPartitionSpec? = null,
        writeBootCode: Boolean = true,
        diskSignature: Int = (System.currentTimeMillis() and 0xFFFFFFFFL).toInt().let {
            if (it == 0) 0x52554655 else it
        }
    ): ByteArray {
        val mbr = ByteArray(SECTOR_SIZE)
        if (writeBootCode) {
            System.arraycopy(BootRecords.MBR_WIN7_0X0, 0, mbr, 0, BootRecords.MBR_WIN7_0X0.size)
        }
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(440, diskSignature)

        fun writeEntry(slotIndex: Int, spec: MbrPartitionSpec) {
            val base = 446 + slotIndex * 16
            mbr[base + 0] = if (spec.bootable) 0x80.toByte() else 0x00
            // LBA CHS tuple hints matching modern Rufus / Windows formatting
            mbr[base + 1] = 0x20; mbr[base + 2] = 0x21; mbr[base + 3] = 0x00
            mbr[base + 4] = spec.partitionType.toByte()
            mbr[base + 5] = 0xFE.toByte(); mbr[base + 6] = 0xFF.toByte(); mbr[base + 7] = 0xFF.toByte()
            bb.putInt(base + 8, spec.startLba.coerceAtMost(0xFFFFFFFFL).toInt())
            bb.putInt(base + 12, spec.sectors.coerceAtMost(0xFFFFFFFFL).toInt())
        }

        writeEntry(0, primary)
        if (secondary != null) {
            writeEntry(1, secondary)
        }
        mbr[510] = 0x55.toByte()
        mbr[511] = 0xAA.toByte()
        return mbr
    }

    internal fun writeMbrTable(
        driver: UsbMassStorageDriver,
        startLba: Long,
        sectors: Long,
        partitionType: Int = 0x0C,
        bootable: Boolean = true,
        writeBootCode: Boolean = true
    ) {
        writeMbrTable(
            driver = driver,
            primary = MbrPartitionSpec(startLba, sectors, partitionType, bootable = bootable),
            secondary = null,
            writeBootCode = writeBootCode
        )
    }

    internal fun writeMbrTable(
        driver: UsbMassStorageDriver,
        primary: MbrPartitionSpec,
        secondary: MbrPartitionSpec? = null,
        writeBootCode: Boolean = true,
        diskSignature: Int = if (secondary?.partitionType == 0xEF) {
            BootRecords.MBR_UEFI_MARKER
        } else {
            (System.currentTimeMillis() and 0xFFFFFFFFL).toInt().let { if (it == 0) 0x52554655 else it }
        }
    ) {
        val mbr = buildMbrSector(primary, secondary, writeBootCode, diskSignature)
        driver.writeBlocks(0L, mbr, SECTOR_SIZE)
    }

    internal fun buildGptLayout(
        totalBlocks: Long,
        partitions: List<GptPartitionSpec>,
        writeProtectiveMessage: Boolean = false,
        diskGuidStr: String = UUID.randomUUID().toString().uppercase(Locale.US)
    ): GptLayout {
        val backupHeaderLba = totalBlocks - 1L
        val firstUsableLba = 34L
        val lastUsableLba = totalBlocks - 34L

        // Protective MBR (type 0xEE), optionally with Rufus Legacy-BIOS warning stub
        val pmbr = ByteArray(SECTOR_SIZE)
        if (writeProtectiveMessage) {
            System.arraycopy(BootRecords.MBR_MSG_RUFUS_0X0, 0, pmbr, 0, BootRecords.MBR_MSG_RUFUS_0X0.size)
        }
        val pbb = ByteBuffer.wrap(pmbr).order(ByteOrder.LITTLE_ENDIAN)
        pmbr[446] = 0x00
        pmbr[447] = 0x00; pmbr[448] = 0x02; pmbr[449] = 0x00
        pmbr[450] = 0xEE.toByte()
        pmbr[451] = 0xFF.toByte(); pmbr[452] = 0xFF.toByte(); pmbr[453] = 0xFF.toByte()
        pbb.putInt(454, 1)
        pbb.putInt(458, (totalBlocks - 1L).coerceAtMost(0xFFFFFFFFL).toInt())
        pmbr[510] = 0x55.toByte()
        pmbr[511] = 0xAA.toByte()

        // 128 GPT partition entries × 128 bytes = 16 KB (32 sectors)
        val entries = ByteArray(32 * SECTOR_SIZE)
        val ebb = ByteBuffer.wrap(entries).order(ByteOrder.LITTLE_ENDIAN)
        val diskGuid = mixedEndianGuid(diskGuidStr)

        partitions.take(128).forEachIndexed { idx, spec ->
            val base = idx * 128
            val typeGuid = mixedEndianGuid(spec.typeGuid)
            val uniqueGuid = mixedEndianGuid(UUID.randomUUID().toString().uppercase(Locale.US))
            System.arraycopy(typeGuid, 0, entries, base, 16)
            System.arraycopy(uniqueGuid, 0, entries, base + 16, 16)
            ebb.putLong(base + 32, spec.startLba)
            ebb.putLong(base + 40, spec.endLba)
            ebb.putLong(base + 48, spec.attributes)
            val labelUtf16 = spec.name.toByteArray(Charsets.UTF_16LE)
            System.arraycopy(labelUtf16, 0, entries, base + 56, labelUtf16.size.coerceAtMost(72))
        }

        val entriesCrc = crc32(entries, 0, entries.size)

        fun buildGptHeader(myLba: Long, altLba: Long, entriesLba: Long): ByteArray {
            val h = ByteArray(SECTOR_SIZE)
            val hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            System.arraycopy("EFI PART".toByteArray(Charsets.US_ASCII), 0, h, 0, 8)
            hb.putInt(8, 0x00010000) // Revision 1.0
            hb.putInt(12, 92) // HeaderSize
            hb.putInt(16, 0) // HeaderCRC32 placeholder
            hb.putLong(24, myLba)
            hb.putLong(32, altLba)
            hb.putLong(40, firstUsableLba)
            hb.putLong(48, lastUsableLba)
            System.arraycopy(diskGuid, 0, h, 56, 16)
            hb.putLong(72, entriesLba)
            hb.putInt(80, 128) // NumEntries
            hb.putInt(84, 128) // EntrySize
            hb.putInt(88, entriesCrc)
            val headerCrc = crc32(h, 0, 92)
            hb.putInt(16, headerCrc)
            return h
        }

        return GptLayout(
            protectiveMbr = pmbr,
            primaryHeader = buildGptHeader(1L, backupHeaderLba, 2L),
            entries = entries,
            backupHeader = buildGptHeader(backupHeaderLba, 1L, totalBlocks - 33L)
        )
    }

    internal fun writeGptTables(
        driver: UsbMassStorageDriver,
        totalBlocks: Long,
        partStartLba: Long,
        partEndLba: Long,
        partName: String = "BootUSB Windows",
        writeProtectiveMessage: Boolean = false
    ) {
        writeGptTables(
            driver = driver,
            totalBlocks = totalBlocks,
            partitions = listOf(GptPartitionSpec(partStartLba, partEndLba, partName)),
            writeProtectiveMessage = writeProtectiveMessage
        )
    }

    internal fun writeGptTables(
        driver: UsbMassStorageDriver,
        totalBlocks: Long,
        partitions: List<GptPartitionSpec>,
        writeProtectiveMessage: Boolean = false
    ) {
        val layout = buildGptLayout(totalBlocks, partitions, writeProtectiveMessage)
        val backupHeaderLba = totalBlocks - 1L
        val backupEntriesLba = totalBlocks - 33L

        driver.writeBlocks(0L, layout.protectiveMbr, SECTOR_SIZE)
        driver.writeBlocks(1L, layout.primaryHeader, SECTOR_SIZE)
        driver.writeBlocks(2L, layout.entries, layout.entries.size)
        if (writeProtectiveMessage) {
            val msgBuf = ByteArray(8 * SECTOR_SIZE) // 4 KB at LBA 34
            val copyLen = BootRecords.UEFI_ONLY_BIOS_MSG.size.coerceAtMost(msgBuf.size)
            System.arraycopy(BootRecords.UEFI_ONLY_BIOS_MSG, 0, msgBuf, 0, copyLen)
            driver.writeBlocks(34L, msgBuf, msgBuf.size)
        }
        driver.writeBlocks(backupEntriesLba, layout.entries, layout.entries.size)
        driver.writeBlocks(backupHeaderLba, layout.backupHeader, SECTOR_SIZE)
    }

    private fun crc32(data: ByteArray, offset: Int, len: Int): Int {
        val crc = CRC32()
        crc.update(data, offset, len)
        return crc.value.toInt()
    }

    private fun mixedEndianGuid(uuidStr: String): ByteArray {
        val hex = uuidStr.replace("-", "")
        val out = ByteArray(16)
        // Mixed-endian UEFI/GPT layout: 4-2-2 LE, then 2-6 BE
        fun b(idx: Int): Byte = hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        out[0] = b(3); out[1] = b(2); out[2] = b(1); out[3] = b(0)
        out[4] = b(5); out[5] = b(4)
        out[6] = b(7); out[7] = b(6)
        for (i in 8 until 16) out[i] = b(i)
        return out
    }

    // -------------------------------------------------------------------------
    // FAT32 Short Name (8.3) & Directory Entry Helpers
    // -------------------------------------------------------------------------

    internal fun makeUniqueShortName(rawName: String, used: Set<String>): ByteArray {
        val clean = rawName.uppercase(Locale.US).replace(Regex("[^A-Z0-9!#$%&'()\\-@^_`{}~.]"), "_")
        val dotIdx = clean.lastIndexOf('.')
        val baseRaw = if (dotIdx > 0) clean.substring(0, dotIdx) else clean
        val extRaw = if (dotIdx > 0) clean.substring(dotIdx + 1) else ""
        val base = baseRaw.replace(".", "").ifEmpty { "FILE" }
        val ext = extRaw.replace(".", "").take(3)

        fun pack(b: String, e: String): ByteArray {
            val out = ByteArray(11) { 0x20 }
            val bs = b.take(8).toByteArray(Charsets.US_ASCII)
            val es = e.take(3).toByteArray(Charsets.US_ASCII)
            System.arraycopy(bs, 0, out, 0, bs.size)
            System.arraycopy(es, 0, out, 8, es.size)
            return out
        }

        val simple = pack(base, ext)
        val fitsSimple = base.length <= 8 && extRaw.length <= 3 &&
            rawName == rawName.trim() &&
            !used.contains(String(simple, Charsets.US_ASCII))
        if (fitsSimple && !rawName.contains(' ')) {
            return simple
        }

        for (num in 1..99999) {
            val suffix = "~$num"
            val truncatedBase = base.take((8 - suffix.length).coerceAtLeast(1)) + suffix
            val cand = pack(truncatedBase, ext)
            val key = String(cand, Charsets.US_ASCII)
            if (!used.contains(key)) return cand
        }
        return simple
    }

    private const val DEFAULT_DOS_DATE = ((2026 - 1980) shl 9) or (1 shl 5) or 1
    private const val DEFAULT_DOS_TIME = (12 shl 11)

    internal fun currentDosDateTime(): Pair<Int, Int> {
        val cal = java.util.Calendar.getInstance()
        val year = cal.get(java.util.Calendar.YEAR).coerceIn(1980, 2107)
        val month = (cal.get(java.util.Calendar.MONTH) + 1).coerceIn(1, 12)
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH).coerceIn(1, 31)
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY).coerceIn(0, 23)
        val min = cal.get(java.util.Calendar.MINUTE).coerceIn(0, 59)
        val sec = (cal.get(java.util.Calendar.SECOND) / 2).coerceIn(0, 29)
        val dosDate = ((year - 1980) shl 9) or (month shl 5) or day
        val dosTime = (hour shl 11) or (min shl 5) or sec
        return dosDate to dosTime
    }

    internal fun writeShortEntry(
        buf: ByteArray,
        offset: Int,
        name11: ByteArray,
        attr: Int,
        cluster: Long,
        size: Long,
        dosDate: Int = DEFAULT_DOS_DATE,
        dosTime: Int = DEFAULT_DOS_TIME
    ) {
        System.arraycopy(name11, 0, buf, offset, 11)
        buf[offset + 11] = attr.toByte()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(offset + 14, dosTime.toShort()) // DIR_CrtTime
        bb.putShort(offset + 16, dosDate.toShort()) // DIR_CrtDate
        bb.putShort(offset + 18, dosDate.toShort()) // DIR_LstAccDate
        bb.putShort(offset + 20, ((cluster ushr 16) and 0xFFFFL).toShort())
        bb.putShort(offset + 22, dosTime.toShort()) // DIR_WrtTime
        bb.putShort(offset + 24, dosDate.toShort()) // DIR_WrtDate
        bb.putShort(offset + 26, (cluster and 0xFFFFL).toShort())
        bb.putInt(offset + 28, size.toInt())
    }

    internal fun shortNameChecksum(name11: ByteArray): Int {
        var sum = 0
        for (i in 0 until 11) {
            sum = (if ((sum and 1) != 0) 0x80 else 0) + (sum ushr 1) + (name11[i].toInt() and 0xFF)
            sum = sum and 0xFF
        }
        return sum
    }

    internal fun sanitizeVolumeLabel(raw: String): ByteArray {
        val cleaned = raw.uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9_\\- ]"), "")
            .trim()
            .ifBlank { "BOOTUSB" }
            .take(11)
        val out = ByteArray(11) { 0x20 }
        cleaned.toByteArray(Charsets.US_ASCII).copyInto(out)
        return out
    }
}
