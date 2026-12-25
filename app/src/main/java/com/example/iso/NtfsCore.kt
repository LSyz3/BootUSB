package com.example.iso

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale

/**
 * Pure-Kotlin NTFS 3.1 binary structure builder (spec-compliant with Windows `ntfs.sys`, `chkdsk`, and `ntfs-3g`).
 * Shared by both [com.example.hardware.UsbFormatter] (Tools -> USB Format NTFS) and [NtfsUsbWriter]
 * (Windows ISO -> NTFS writer with unsplit >4 GiB `install.wim` support).
 */
object NtfsCore {

    const val SECTOR_SIZE = 512
    const val MFT_RECORD_SIZE = 1024
    const val INDX_BLOCK_SIZE = 4096
    const val MFT_USER_START = 24L
    const val SYSTEM_RECORDS_COUNT = 24L // 0..11 active metadata, 12..23 reserved
    const val ROOT_MFT_RECORD = 5L
    const val DEFAULT_SECURITY_ID = 0x100

    // MFT flags
    const val MFT_FLAG_IN_USE = 0x0001
    const val MFT_FLAG_DIRECTORY = 0x0002

    // Attribute type IDs
    const val ATTR_STANDARD_INFO = 0x10
    const val ATTR_FILE_NAME = 0x30
    const val ATTR_VOLUME_NAME = 0x60
    const val ATTR_VOLUME_INFO = 0x70
    const val ATTR_DATA = 0x80
    const val ATTR_INDEX_ROOT = 0x90
    const val ATTR_INDEX_ALLOCATION = 0xA0
    const val ATTR_BITMAP = 0xB0

    // DOS file attribute flags
    const val FILE_ATTR_READONLY = 0x0001
    const val FILE_ATTR_HIDDEN = 0x0002
    const val FILE_ATTR_SYSTEM = 0x0004
    const val FILE_ATTR_ARCHIVE = 0x0020
    const val FILE_ATTR_INDEX_VIEW = 0x10000000 // Duplicate dir flag stored in $FILE_NAME

    // NTFS FILE_NAME namespaces
    const val NS_POSIX = 0x00
    const val NS_WIN32 = 0x01
    const val NS_DOS = 0x02
    const val NS_WIN32_AND_DOS = 0x03

    // Collation rules
    const val COLLATION_FILENAME = 0x01
    const val COLLATION_ULONG = 0x11
    const val COLLATION_SECURITY_HASH = 0x12

    // Index entry flags
    const val INDEX_ENTRY_NODE = 0x01
    const val INDEX_ENTRY_END = 0x02

    // $SDS mirror offset (256 KiB) per NTFS 3.1 spec
    const val SDS_MIRROR_OFFSET = 0x40000
    const val SDS_HEADER_SIZE = 20

    // Windows FILETIME epoch offset from Unix epoch (1601-01-01 to 1970-01-01) in 100ns ticks
    private const val FILETIME_EPOCH_OFFSET_100NS = 116444736000000000L

    data class DataRun(val lcn: Long, val lengthClusters: Long)

    data class DirIndexItem(
        val mftRecord: Long,
        val sequenceNumber: Int,
        val parentMftRecord: Long,
        val parentSequenceNumber: Int,
        val name: String,
        val namespace: Int,
        val fileAttrs: Int,
        val dataSize: Long,
        val allocatedSize: Long,
        val fileTime: Long
    )

    data class BuiltDirectoryIndex(
        val indexRootBytes: ByteArray,
        val indxBlocks: ByteArray, // multiple of INDX_BLOCK_SIZE (empty if small resident dir)
        val bitmapBytes: ByteArray // empty if small resident dir
    )

    fun currentFileTime(): Long =
        System.currentTimeMillis() * 10_000L + FILETIME_EPOCH_OFFSET_100NS

    /**
     * Standard 64-bit NTFS file reference: low 48 bits = MFT record number, high 16 bits = sequence number.
     */
    fun fileReference(recordNumber: Long, sequenceNumber: Int): Long =
        (recordNumber and 0x0000FFFFFFFFFFFFL) or ((sequenceNumber.toLong() and 0xFFFFL) shl 48)

    fun sequenceForSystemRecord(recordNumber: Long): Int = when (recordNumber) {
        0L -> 1
        in 1L..15L -> recordNumber.toInt()
        else -> 1
    }

    /**
     * Builds the 512-byte NTFS 3.1 Volume Boot Record (VBR).
     * Note: BPB TotalSectors MUST be `partSectors - 1` because NTFS places the backup boot sector at that offset.
     */
    fun buildBootSector(
        partStartLba: Long,
        partSectors: Long,
        sectorsPerCluster: Int,
        mftStartLcn: Long,
        mftMirrStartLcn: Long,
        volumeSerial: Long
    ): ByteArray {
        val vbr = ByteArray(SECTOR_SIZE)
        val bb = ByteBuffer.wrap(vbr).order(ByteOrder.LITTLE_ENDIAN)
        val clusterBytes = sectorsPerCluster * SECTOR_SIZE

        // Jump instruction + OEM ID
        vbr[0] = 0xEB.toByte()
        vbr[1] = 0x52.toByte()
        vbr[2] = 0x90.toByte()
        System.arraycopy("NTFS    ".toByteArray(Charsets.US_ASCII), 0, vbr, 3, 8)

        // BPB
        bb.putShort(11, SECTOR_SIZE.toShort()) // BytesPerSector
        vbr[13] = sectorsPerCluster.toByte() // SectorsPerCluster
        bb.putShort(14, 0) // ReservedSectors (must be 0 for NTFS)
        // 16..20 zero
        vbr[21] = 0xF8.toByte() // MediaDescriptor
        // 22..23 zero
        bb.putShort(24, 63) // SectorsPerTrack
        bb.putShort(26, 255) // NumberOfHeads
        bb.putInt(28, partStartLba.coerceAtMost(0xFFFFFFFFL).toInt()) // HiddenSectors
        // 32..39 zero
        bb.putInt(40 - 4, 0x00800080) // NtfsReserved/Drive hint at 0x24
        bb.putLong(40, (partSectors - 1L).coerceAtLeast(1L)) // TotalSectors
        bb.putLong(48, mftStartLcn) // MftStartLCN
        bb.putLong(56, mftMirrStartLcn) // MftMirrStartLCN
        vbr[64] = 0xF6.toByte() // ClustersPerFileRecordSegment: -10 => 2^10 = 1024 B
        vbr[68] = if (clusterBytes <= INDX_BLOCK_SIZE) {
            (INDX_BLOCK_SIZE / clusterBytes).toByte()
        } else {
            0xF4.toByte() // -12 => 2^12 = 4096 B
        }
        bb.putLong(72, volumeSerial) // VolumeSerialNumber (8 bytes)
        bb.putInt(80, 0) // Checksum

        // Populate genuine Windows NTFS boot code from BootRecords (ms-sys / Rufus)
        System.arraycopy(BootRecords.NTFS_BR_0X0, 0, vbr, 0, BootRecords.NTFS_BR_0X0.size)
        System.arraycopy(BootRecords.NTFS_BR_0X54, 0, vbr, 84, SECTOR_SIZE - 84)

        vbr[510] = 0x55.toByte()
        vbr[511] = 0xAA.toByte()
        return vbr
    }

    /**
     * Builds the full 8192-byte NTFS `$Boot` system stream (VBR sector 0 + bootmgr stage-2 sectors 1..8),
     * aligned upward to [clusterBytes] when larger than 8192B.
     */
    fun buildBootArea(
        partStartLba: Long,
        partSectors: Long,
        sectorsPerCluster: Int,
        mftStartLcn: Long,
        mftMirrStartLcn: Long,
        volumeSerial: Long,
        clusterBytes: Int = sectorsPerCluster * SECTOR_SIZE
    ): Pair<ByteArray, ByteArray> {
        val vbr = buildBootSector(
            partStartLba = partStartLba,
            partSectors = partSectors,
            sectorsPerCluster = sectorsPerCluster,
            mftStartLcn = mftStartLcn,
            mftMirrStartLcn = mftMirrStartLcn,
            volumeSerial = volumeSerial
        )
        val allocSize = (((8192 + clusterBytes - 1) / clusterBytes) * clusterBytes).coerceAtLeast(8192)
        val bootArea = ByteArray(allocSize)
        System.arraycopy(vbr, 0, bootArea, 0, SECTOR_SIZE)
        System.arraycopy(BootRecords.NTFS_BR_0X54, 0, bootArea, 84, BootRecords.NTFS_BR_0X54.size)
        return vbr to bootArea
    }

    /**
     * Applies NTFS multi-sector Update Sequence Array (USA) fixups to an MFT record (1024B) or INDX block (4096B).
     */
    fun applyUsaFixup(block: ByteArray, usaOffset: Int, usn: Int = 1) {
        val numSectors = block.size / SECTOR_SIZE
        val usaCount = numSectors + 1
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(4, usaOffset.toShort())
        bb.putShort(6, usaCount.toShort())
        bb.putShort(usaOffset, usn.toShort())
        for (s in 0 until numSectors) {
            val endOff = s * SECTOR_SIZE + SECTOR_SIZE - 2
            val orig = bb.getShort(endOff)
            bb.putShort(usaOffset + 2 + s * 2, orig)
            bb.putShort(endOff, usn.toShort())
        }
    }

    /**
     * Encodes contiguous or fragmented NTFS non-resident data runs (mapping pairs array).
     */
    fun encodeDataRuns(runs: List<DataRun>): ByteArray {
        val out = ArrayList<Byte>(runs.size * 10 + 1)
        var prevLcn = 0L
        for (run in runs) {
            if (run.lengthClusters <= 0L) continue
            val lenBytes = encodeSignedLe(run.lengthClusters)
            val isSparse = run.lcn < 0L
            val offBytes = if (isSparse) ByteArray(0) else encodeSignedLe(run.lcn - prevLcn)
            if (!isSparse) {
                prevLcn = run.lcn
            }
            val header = ((offBytes.size and 0x0F) shl 4) or (lenBytes.size and 0x0F)
            out.add(header.toByte())
            for (b in lenBytes) out.add(b)
            for (b in offBytes) out.add(b)
        }
        out.add(0x00) // Terminator
        return out.toByteArray()
    }

    private fun encodeSignedLe(value: Long): ByteArray {
        val tmp = ByteArray(8)
        for (i in 0 until 8) {
            tmp[i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
        var n = 8
        while (n > 1) {
            val top = tmp[n - 1].toInt() and 0xFF
            val prev = tmp[n - 2].toInt() and 0xFF
            if ((top == 0x00 && (prev and 0x80) == 0) || (top == 0xFF && (prev and 0x80) != 0)) {
                n--
            } else {
                break
            }
        }
        return tmp.copyOf(n)
    }

    /**
     * Generates the standard 128 KiB NTFS 3.1 `$UpCase` table covering BMP U+0000..U+FFFF.
     */
    fun buildUpCaseTable(): ByteArray {
        val buf = ByteArray(65536 * 2)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        for (cp in 0..0xFFFF) {
            val upper = when (cp) {
                0x00DF, 0x0131, 0x017F -> cp // Keep identity to match Windows NTFS $UpCase
                else -> cp.toChar().uppercaseChar().code
            }
            bb.putShort(cp * 2, upper.toShort())
        }
        return buf
    }

    /**
     * Fills a chunk of the NTFS `$Bitmap` stream covering cluster indices
     * `[firstBit, firstBit + byteLen * 8)`:
     * - `[0, usedClustersEnd)` -> 1 (allocated)
     * - `[usedClustersEnd, totalClusters)` -> 0 (free)
     * - `[totalClusters, +∞)` -> 1 (trailing bits past end of volume marked unavailable per mkntfs)
     */
    fun fillClusterBitmapChunk(
        buf: ByteArray,
        byteOffset: Long,
        byteLen: Int,
        usedClustersEnd: Long,
        totalClusters: Long
    ) {
        Arrays.fill(buf, 0, byteLen, 0.toByte())
        val firstBit = byteOffset * 8L
        val lastBit = firstBit + byteLen.toLong() * 8L
        if (firstBit < usedClustersEnd) {
            val endBit = lastBit.coerceAtMost(usedClustersEnd)
            for (bit in firstBit until endBit) {
                val idx = ((bit - firstBit) / 8L).toInt()
                buf[idx] = (buf[idx].toInt() or (1 shl (bit % 8L).toInt())).toByte()
            }
        }
        if (lastBit > totalClusters) {
            val startBit = firstBit.coerceAtLeast(totalClusters)
            for (bit in startBit until lastBit) {
                val idx = ((bit - firstBit) / 8L).toInt()
                buf[idx] = (buf[idx].toInt() or (1 shl (bit % 8L).toInt())).toByte()
            }
        }
    }

    /**
     * Compares two strings using NTFS `$UpCase` case-insensitive UTF-16LE code unit order.
     */
    fun compareNamesUpCase(a: String, b: String, upCase: ByteArray): Int {
        val minLen = minOf(a.length, b.length)
        var firstCaseDiff = 0
        for (i in 0 until minLen) {
            val ca = a[i].code and 0xFFFF
            val cb = b[i].code and 0xFFFF
            if (firstCaseDiff == 0 && ca != cb) {
                firstCaseDiff = ca - cb
            }
            val ua = ((upCase[ca * 2].toInt() and 0xFF) or ((upCase[ca * 2 + 1].toInt() and 0xFF) shl 8))
            val ub = ((upCase[cb * 2].toInt() and 0xFF) or ((upCase[cb * 2 + 1].toInt() and 0xFF) shl 8))
            if (ua != ub) return ua - ub
        }
        if (a.length != b.length) return a.length - b.length
        return firstCaseDiff
    }

    /**
     * Standard NTFS 3.1 `$AttrDef` table (15 attribute definitions + 1 zero terminator = 2560 bytes).
     */
    fun buildAttrDefTable(): ByteArray {
        data class Def(val name: String, val type: Int, val collation: Int, val flags: Int, val min: Long, val max: Long)
        val defs = listOf(
            Def("\$STANDARD_INFORMATION", 0x10, 0, 0x40, 48, 72),
            Def("\$ATTRIBUTE_LIST", 0x20, 0, 0x80, 0, -1),
            Def("\$FILE_NAME", 0x30, 0, 0x42, 68, 578),
            Def("\$OBJECT_ID", 0x40, 0, 0x40, 0, 256),
            Def("\$SECURITY_DESCRIPTOR", 0x50, 0, 0x80, 0, -1),
            Def("\$VOLUME_NAME", 0x60, 0, 0x40, 2, 256),
            Def("\$VOLUME_INFORMATION", 0x70, 0, 0x40, 12, 12),
            Def("\$DATA", 0x80, 0, 0x00, 0, -1),
            Def("\$INDEX_ROOT", 0x90, 0, 0x40, 0, -1),
            Def("\$INDEX_ALLOCATION", 0xA0, 0, 0x80, 0, -1),
            Def("\$BITMAP", 0xB0, 0, 0x80, 0, -1),
            Def("\$REPARSE_POINT", 0xC0, 0, 0x80, 0, 16384),
            Def("\$EA_INFORMATION", 0xD0, 0, 0x40, 8, 8),
            Def("\$EA", 0xE0, 0, 0x00, 0, 65536),
            Def("\$LOGGED_UTILITY_STREAM", 0x100, 0, 0x80, 0, 65536)
        )
        val out = ByteArray((defs.size + 1) * 160)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for ((idx, d) in defs.withIndex()) {
            val base = idx * 160
            val labelBytes = d.name.toByteArray(Charsets.UTF_16LE)
            System.arraycopy(labelBytes, 0, out, base, labelBytes.size.coerceAtMost(128))
            bb.putInt(base + 128, d.type)
            bb.putInt(base + 132, 0) // displayRule
            bb.putInt(base + 136, d.collation)
            bb.putInt(base + 140, d.flags)
            bb.putLong(base + 144, d.min)
            bb.putLong(base + 152, d.max)
        }
        return out
    }

    /**
     * Exact NTFS security descriptor hash algorithm (`ntfs_sd_hash`).
     */
    fun computeSecurityDescriptorHash(sdBytes: ByteArray): Int {
        val bb = ByteBuffer.wrap(sdBytes).order(ByteOrder.LITTLE_ENDIAN)
        var hash = 0
        var i = 0
        while (i + 4 <= sdBytes.size) {
            val word = bb.getInt(i)
            hash = word + ((hash shl 3) or (hash ushr 29))
            i += 4
        }
        return hash
    }

    /**
     * Builds the minimal NTFS 3.1 `$Secure` data stream (`$SDS`) with a single `Everyone: Full Control`
     * self-relative Security Descriptor (ID `0x100`), mirrored at offset `0x40000` (256 KiB).
     */
    data class SecurePayload(
        val sdsBytes: ByteArray,
        val siiIndexRoot: ByteArray,
        val sdhIndexRoot: ByteArray,
        val securityHash: Int,
        val securityId: Int
    )

    fun buildSecurePayload(clusterBytes: Int = 4096): SecurePayload {
        val clustersPerIndexBlock = if (clusterBytes <= INDX_BLOCK_SIZE) {
            (INDX_BLOCK_SIZE / clusterBytes).coerceAtLeast(1)
        } else {
            0xF4 // signed -12 => 4096 B
        }
        // Owner: Administrators (S-1-5-32-544), Group: Administrators (S-1-5-32-544)
        // DACL: ACCESS_ALLOWED_ACE for Everyone (S-1-1-0) with GENERIC_ALL / FULL_CONTROL (0x001F01FF)
        val ownerSid = byteArrayOf(
            1, 2, 0, 0, 0, 0, 0, 5, // S-1-5
            0x20, 0x00, 0x00, 0x00, // 32
            0x20, 0x02, 0x00, 0x00  // 544
        )
        val everyoneSid = byteArrayOf(
            1, 1, 0, 0, 0, 0, 0, 1, // S-1-1
            0, 0, 0, 0              // 0
        )
        // ACL (8B header) + 1 ACE (8B header + 12B Everyone SID = 20B) = 28B
        val daclSize = 8 + 20
        val ownerOffset = 20 + daclSize
        val groupOffset = ownerOffset + ownerSid.size
        val sdSize = groupOffset + ownerSid.size // 80 bytes (already multiple of 4)
        val sd = ByteArray(sdSize)
        val sbb = ByteBuffer.wrap(sd).order(ByteOrder.LITTLE_ENDIAN)
        sd[0] = 1 // Revision
        sd[1] = 0 // Sbz1
        sbb.putShort(2, 0x8004.toShort()) // SE_SELF_RELATIVE | SE_DACL_PRESENT
        sbb.putInt(4, ownerOffset)
        sbb.putInt(8, groupOffset)
        sbb.putInt(12, 0) // SACL offset
        sbb.putInt(16, 20) // DACL offset
        // DACL header
        sd[20] = 2 // ACL_REVISION
        sbb.putShort(22, daclSize.toShort())
        sbb.putShort(24, 1) // AceCount
        // ACE: ACCESS_ALLOWED_ACE
        sd[28] = 0 // type = ACCESS_ALLOWED
        sd[29] = 0x03 // OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE
        sbb.putShort(30, 20) // AceSize
        sbb.putInt(32, 0x001F01FF) // Full control
        System.arraycopy(everyoneSid, 0, sd, 36, everyoneSid.size)
        // Owner & Group SIDs
        System.arraycopy(ownerSid, 0, sd, ownerOffset, ownerSid.size)
        System.arraycopy(ownerSid, 0, sd, groupOffset, ownerSid.size)

        val hash = computeSecurityDescriptorHash(sd)
        val secId = DEFAULT_SECURITY_ID
        val entryLen = SDS_HEADER_SIZE + sd.size
        val alignedLen = (entryLen + 15) and 15.inv()

        val sds = ByteArray(SDS_MIRROR_OFFSET + alignedLen)
        val sdsBb = ByteBuffer.wrap(sds).order(ByteOrder.LITTLE_ENDIAN)
        for (copyBase in listOf(0, SDS_MIRROR_OFFSET)) {
            sdsBb.putInt(copyBase + 0, hash)
            sdsBb.putInt(copyBase + 4, secId)
            sdsBb.putLong(copyBase + 8, copyBase.toLong())
            sdsBb.putInt(copyBase + 16, entryLen)
            System.arraycopy(sd, 0, sds, copyBase + SDS_HEADER_SIZE, sd.size)
        }

        // $SII index root (collation = ULONG, key = 4B securityId, data = 20B SDS header)
        val siiEntry = ByteArray(40) // 16B hdr + 20B data + 4B key = 40B
        val siiBb = ByteBuffer.wrap(siiEntry).order(ByteOrder.LITTLE_ENDIAN)
        siiBb.putShort(0, 20) // dataOffset
        siiBb.putShort(2, 20) // dataLength
        siiBb.putShort(8, 40) // entryLength
        siiBb.putShort(10, 4) // keyLength
        siiBb.putInt(12, 0) // flags
        siiBb.putInt(16, secId) // key
        siiBb.putInt(20, hash) // data: hash
        siiBb.putInt(24, secId) // data: securityId
        siiBb.putLong(28, 0L) // data: offset
        siiBb.putInt(36, entryLen) // data: length
        val siiRoot = buildSmallIndexRoot(0, COLLATION_ULONG, INDX_BLOCK_SIZE, listOf(siiEntry)).also {
            it[12] = clustersPerIndexBlock.toByte()
        }

        // $SDH index root (collation = SECURITY_HASH, key = 8B [hash, secId], data = 20B SDS header + 4B pad)
        val sdhEntry = ByteArray(48) // 16B hdr + 8B key + 24B data = 48B
        val sdhBb = ByteBuffer.wrap(sdhEntry).order(ByteOrder.LITTLE_ENDIAN)
        sdhBb.putShort(0, 24) // dataOffset
        sdhBb.putShort(2, 20) // dataLength
        sdhBb.putShort(8, 48) // entryLength
        sdhBb.putShort(10, 8) // keyLength
        sdhBb.putInt(12, 0) // flags
        sdhBb.putInt(16, hash) // key: hash
        sdhBb.putInt(20, secId) // key: securityId
        sdhBb.putInt(24, hash) // data: hash
        sdhBb.putInt(28, secId) // data: securityId
        sdhBb.putLong(32, 0L) // data: offset
        sdhBb.putInt(40, entryLen) // data: length
        sdhBb.putInt(44, 0x00490049) // "II" marker pad used by NTFS
        val sdhRoot = buildSmallIndexRoot(0, COLLATION_SECURITY_HASH, INDX_BLOCK_SIZE, listOf(sdhEntry)).also {
            it[12] = clustersPerIndexBlock.toByte()
        }

        return SecurePayload(
            sdsBytes = sds,
            siiIndexRoot = siiRoot,
            sdhIndexRoot = sdhRoot,
            securityHash = hash,
            securityId = secId
        )
    }

    private fun buildSmallIndexRoot(
        attrType: Int,
        collationRule: Int,
        indexBlockSize: Int,
        entries: List<ByteArray>
    ): ByteArray {
        val entriesBytes = entries.sumOf { it.size }
        val endEntrySize = 16
        val totalEntriesLen = 16 + entriesBytes + endEntrySize
        val out = ByteArray(16 + totalEntriesLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        // INDEX_ROOT header (16 bytes)
        bb.putInt(0, attrType)
        bb.putInt(4, collationRule)
        bb.putInt(8, indexBlockSize)
        out[12] = 1 // clustersPerIndexBlock (overridden by caller if needed)
        // INDEX_HEADER (16 bytes)
        bb.putInt(16 + 0, 16) // entriesOffset
        bb.putInt(16 + 4, totalEntriesLen)
        bb.putInt(16 + 8, totalEntriesLen)
        bb.putInt(16 + 12, 0) // flags = small index (fits in root)
        var pos = 32
        for (e in entries) {
            System.arraycopy(e, 0, out, pos, e.size)
            pos += e.size
        }
        // END entry
        bb.putShort(pos + 8, endEntrySize.toShort())
        bb.putInt(pos + 12, INDEX_ENTRY_END)
        return out
    }

    /**
     * Builds a complete NTFS `$I30` directory index (resident `$INDEX_ROOT` plus optional B-tree
     * `INDX` blocks and `$BITMAP`) sorted by NTFS `$UpCase` collation.
     */
    fun buildDirectoryIndex(
        items: List<DirIndexItem>,
        clusterBytes: Int,
        upCase: ByteArray,
        rootEntryBudgetBytes: Int = 560
    ): BuiltDirectoryIndex {
        val sorted = items.sortedWith { a, b -> compareNamesUpCase(a.name, b.name, upCase) }
        val entryBytesList = sorted.map { encodeFileNameIndexEntry(it, subNodeVcn = null) }
        val clustersPerIndexBlock = if (clusterBytes <= INDX_BLOCK_SIZE) {
            (INDX_BLOCK_SIZE / clusterBytes).coerceAtLeast(1)
        } else {
            0xF4 // signed -12 => 4096 B
        }

        // Check if all entries fit directly in resident $INDEX_ROOT
        val smallTotal = 16 + 16 + entryBytesList.sumOf { it.size } + 16
        if (smallTotal <= rootEntryBudgetBytes) {
            val root = buildSmallIndexRoot(ATTR_FILE_NAME, COLLATION_FILENAME, INDX_BLOCK_SIZE, entryBytesList)
            root[12] = clustersPerIndexBlock.toByte()
            return BuiltDirectoryIndex(root, ByteArray(0), ByteArray(0))
        }

        // Multi-level bottom-up B-tree builder using 4096-byte INDX blocks
        val indxBlocksList = ArrayList<ByteArray>()
        val indxHeaderOffset = 24 // INDX magic(4) + usa_ofs(2) + usa_cnt(2) + lsn(8) + vcn(8)
        val usaOffset = 40 // 40 + 18 = 58 -> padded to 64
        val nodeHeaderSize = 16
        val firstEntryOffset = 64 - indxHeaderOffset // relative to nodeHeader start (offset 24): 40
        val maxNodeEntriesBytes = INDX_BLOCK_SIZE - 64 - 24 // reserve 24B for END (+ optional VCN) entry

        // Helper: serialize one INDX block
        fun emitIndxBlock(entries: List<ByteArray>, endSubNodeVcn: Long?): Long {
            val vcn = indxBlocksList.size.toLong()
            val block = ByteArray(INDX_BLOCK_SIZE)
            val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
            System.arraycopy("INDX".toByteArray(Charsets.US_ASCII), 0, block, 0, 4)
            bb.putLong(16, vcn)
            var pos = 64
            for (e in entries) {
                System.arraycopy(e, 0, block, pos, e.size)
                pos += e.size
            }
            val endLen = if (endSubNodeVcn != null) 24 else 16
            bb.putShort(pos + 8, endLen.toShort())
            bb.putInt(pos + 12, if (endSubNodeVcn != null) (INDEX_ENTRY_END or INDEX_ENTRY_NODE) else INDEX_ENTRY_END)
            if (endSubNodeVcn != null) {
                bb.putLong(pos + 16, endSubNodeVcn)
            }
            pos += endLen
            val hasChildren = endSubNodeVcn != null
            bb.putInt(indxHeaderOffset + 0, firstEntryOffset)
            bb.putInt(indxHeaderOffset + 4, pos - indxHeaderOffset)
            bb.putInt(indxHeaderOffset + 8, INDX_BLOCK_SIZE - indxHeaderOffset)
            bb.putInt(indxHeaderOffset + 12, if (hasChildren) 1 else 0)
            applyUsaFixup(block, usaOffset, usn = 1)
            indxBlocksList.add(block)
            return vcn
        }

        // Partition entries into chunks leaving room for separator promotion when needed
        data class Promoted(val separator: DirIndexItem, val leftVcn: Long)
        data class LevelItem(val entry: ByteArray, val item: DirIndexItem)

        var currentLevel: List<LevelItem> = sorted.map { LevelItem(encodeFileNameIndexEntry(it, null), it) }
        var isLeaf = true
        val rootCapacity = (rootEntryBudgetBytes - 16 - 16 - 24).coerceAtLeast(64)

        while (true) {
            val totalSize = currentLevel.sumOf { it.entry.size }
            if (!isLeaf && totalSize <= rootCapacity) {
                // Wait: handled below by breaking when promoted keys fit in root
                break
            }
            val groups = ArrayList<MutableList<LevelItem>>()
            var curGroup = mutableListOf<LevelItem>()
            var curSize = 0
            for (li in currentLevel) {
                if (curGroup.isNotEmpty() && curSize + li.entry.size > maxNodeEntriesBytes) {
                    groups.add(curGroup)
                    curGroup = mutableListOf()
                    curSize = 0
                }
                curGroup.add(li)
                curSize += li.entry.size
            }
            if (curGroup.isNotEmpty()) groups.add(curGroup)

            if (groups.size == 1 && isLeaf) {
                // Single leaf INDX block referenced by $INDEX_ROOT (valid large index)
                val vcn = emitIndxBlock(groups[0].map { it.entry }, endSubNodeVcn = null)
                val root = ByteArray(16 + 16 + 24)
                val rbb = ByteBuffer.wrap(root).order(ByteOrder.LITTLE_ENDIAN)
                rbb.putInt(0, ATTR_FILE_NAME)
                rbb.putInt(4, COLLATION_FILENAME)
                rbb.putInt(8, INDX_BLOCK_SIZE)
                root[12] = clustersPerIndexBlock.toByte()
                rbb.putInt(16 + 0, 16)
                rbb.putInt(16 + 4, 16 + 24)
                rbb.putInt(16 + 8, 16 + 24)
                rbb.putInt(16 + 12, 1) // large index
                rbb.putShort(32 + 8, 24)
                rbb.putInt(32 + 12, INDEX_ENTRY_END or INDEX_ENTRY_NODE)
                rbb.putLong(32 + 16, vcn)
                return assembleLargeIndex(root, indxBlocksList)
            }

            val promoted = ArrayList<Promoted>(groups.size - 1)
            var lastVcn = 0L
            for (gi in groups.indices) {
                val g = groups[gi]
                if (gi < groups.size - 1) {
                    // Promote last entry of this group as separator key in parent
                    val sep = g.removeAt(g.size - 1)
                    val endSub = if (isLeaf) null else extractEndSubNodeVcn(sep.entry)
                    val vcn = emitIndxBlock(g.map { it.entry }, endSubNodeVcn = endSub)
                    promoted.add(Promoted(sep.item, vcn))
                } else {
                    val lastItem = g.last()
                    val endSub = if (isLeaf) null else extractEndSubNodeVcn(lastItem.entry)
                    val entriesForBlock = if (isLeaf) g.map { it.entry } else g.dropLast(1).map { it.entry }
                    lastVcn = emitIndxBlock(entriesForBlock, endSubNodeVcn = endSub)
                }
            }

            val parentEntries = promoted.map {
                LevelItem(encodeFileNameIndexEntry(it.separator, subNodeVcn = it.leftVcn), it.separator)
            }
            val parentBytes = parentEntries.sumOf { it.entry.size }
            if (parentBytes <= rootCapacity) {
                val root = ByteArray(16 + 16 + parentBytes + 24)
                val rbb = ByteBuffer.wrap(root).order(ByteOrder.LITTLE_ENDIAN)
                rbb.putInt(0, ATTR_FILE_NAME)
                rbb.putInt(4, COLLATION_FILENAME)
                rbb.putInt(8, INDX_BLOCK_SIZE)
                root[12] = clustersPerIndexBlock.toByte()
                val totalEntriesLen = 16 + parentBytes + 24
                rbb.putInt(16 + 0, 16)
                rbb.putInt(16 + 4, totalEntriesLen)
                rbb.putInt(16 + 8, totalEntriesLen)
                rbb.putInt(16 + 12, 1) // large index
                var pos = 32
                for (pe in parentEntries) {
                    System.arraycopy(pe.entry, 0, root, pos, pe.entry.size)
                    pos += pe.entry.size
                }
                rbb.putShort(pos + 8, 24)
                rbb.putInt(pos + 12, INDEX_ENTRY_END or INDEX_ENTRY_NODE)
                rbb.putLong(pos + 16, lastVcn)
                return assembleLargeIndex(root, indxBlocksList)
            }

            // Need another internal B-tree level: append a sentinel item carrying `lastVcn`
            val sentinelDummy = ByteArray(24)
            val sbb = ByteBuffer.wrap(sentinelDummy).order(ByteOrder.LITTLE_ENDIAN)
            sbb.putShort(8, 24)
            sbb.putInt(12, INDEX_ENTRY_END or INDEX_ENTRY_NODE)
            sbb.putLong(16, lastVcn)
            currentLevel = parentEntries + LevelItem(sentinelDummy, promoted.last().separator)
            isLeaf = false
        }

        // Unreachable fallback (kept for Kotlin flow exhaustiveness)
        val fallback = buildSmallIndexRoot(ATTR_FILE_NAME, COLLATION_FILENAME, INDX_BLOCK_SIZE, entryBytesList)
        fallback[12] = clustersPerIndexBlock.toByte()
        return BuiltDirectoryIndex(fallback, ByteArray(0), ByteArray(0))
    }

    private fun extractEndSubNodeVcn(entry: ByteArray): Long {
        val len = ByteBuffer.wrap(entry).order(ByteOrder.LITTLE_ENDIAN).getShort(8).toInt() and 0xFFFF
        return ByteBuffer.wrap(entry).order(ByteOrder.LITTLE_ENDIAN).getLong(len - 8)
    }

    private fun assembleLargeIndex(rootBytes: ByteArray, blocks: List<ByteArray>): BuiltDirectoryIndex {
        val allIndx = ByteArray(blocks.size * INDX_BLOCK_SIZE)
        for (i in blocks.indices) {
            System.arraycopy(blocks[i], 0, allIndx, i * INDX_BLOCK_SIZE, INDX_BLOCK_SIZE)
        }
        val bitmapLen = (((blocks.size + 7) / 8) + 7) and 7.inv()
        val bitmap = ByteArray(bitmapLen.coerceAtLeast(8))
        for (i in blocks.indices) {
            bitmap[i / 8] = (bitmap[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
        return BuiltDirectoryIndex(rootBytes, allIndx, bitmap)
    }

    private fun encodeFileNameIndexEntry(item: DirIndexItem, subNodeVcn: Long?): ByteArray {
        val fnAttr = encodeFileNameAttrValue(
            parentRef = fileReference(item.parentMftRecord, item.parentSequenceNumber),
            name = item.name,
            namespace = item.namespace,
            fileAttrs = item.fileAttrs,
            dataSize = item.dataSize,
            allocatedSize = item.allocatedSize,
            fileTime = item.fileTime
        )
        val extraVcn = if (subNodeVcn != null) 8 else 0
        val unaligned = 16 + fnAttr.size + extraVcn
        val entryLen = (unaligned + 7) and 7.inv()
        val out = ByteArray(entryLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(0, fileReference(item.mftRecord, item.sequenceNumber))
        bb.putShort(8, entryLen.toShort())
        bb.putShort(10, fnAttr.size.toShort())
        bb.putInt(12, if (subNodeVcn != null) INDEX_ENTRY_NODE else 0)
        System.arraycopy(fnAttr, 0, out, 16, fnAttr.size)
        if (subNodeVcn != null) {
            bb.putLong(entryLen - 8, subNodeVcn)
        }
        return out
    }

    fun encodeStandardInfo(
        fileTime: Long,
        dosAttrs: Int,
        securityId: Int = DEFAULT_SECURITY_ID
    ): ByteArray {
        val out = ByteArray(72)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(0, fileTime)  // CreationTime
        bb.putLong(8, fileTime)  // LastModificationTime
        bb.putLong(16, fileTime) // LastChangeTime (MFT)
        bb.putLong(24, fileTime) // LastAccessTime
        bb.putInt(32, dosAttrs)
        // 36..51: maxVersions, version, classId, ownerId = 0
        bb.putInt(52, securityId)
        return out
    }

    fun encodeFileNameAttrValue(
        parentRef: Long,
        name: String,
        namespace: Int,
        fileAttrs: Int,
        dataSize: Long,
        allocatedSize: Long,
        fileTime: Long
    ): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_16LE)
        val out = ByteArray(66 + nameBytes.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(0, parentRef)
        bb.putLong(8, fileTime)
        bb.putLong(16, fileTime)
        bb.putLong(24, fileTime)
        bb.putLong(32, fileTime)
        bb.putLong(40, allocatedSize)
        bb.putLong(48, dataSize)
        bb.putInt(56, fileAttrs)
        bb.putInt(60, 0) // ReparseTag / EA
        out[64] = name.length.toByte()
        out[65] = namespace.toByte()
        System.arraycopy(nameBytes, 0, out, 66, nameBytes.size)
        return out
    }

    fun encodeVolumeInfo(major: Int = 3, minor: Int = 1, flags: Int = 0): ByteArray {
        val out = ByteArray(12)
        out[8] = major.toByte()
        out[9] = minor.toByte()
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putShort(10, flags.toShort())
        return out
    }

    fun isValidDos83Name(name: String): Boolean {
        if (name.isEmpty() || name.length > 12) return false
        val upper = name.uppercase(Locale.US)
        if (name != upper) return false
        val parts = name.split('.')
        if (parts.size > 2) return false
        val base = parts[0]
        val ext = if (parts.size == 2) parts[1] else ""
        if (base.isEmpty() || base.length > 8 || ext.length > 3) return false
        val allowed = Regex("^[A-Z0-9!#$%&'()\\-@^_`{}~]+$")
        return allowed.matches(base) && (ext.isEmpty() || allowed.matches(ext))
    }

    /**
     * Stateful builder for a single 1024-byte NTFS MFT record.
     */
    class MftRecordBuilder(
        private val recordNumber: Long,
        private val sequenceNumber: Int,
        private val flags: Int,
        private val hardLinkCount: Int = 1
    ) {
        private val buf = ByteArray(MFT_RECORD_SIZE)
        private val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        private var pos = 56 // First attribute offset (after 48B header + 8B aligned USA)
        private var nextAttrId = 0

        init {
            System.arraycopy("FILE".toByteArray(Charsets.US_ASCII), 0, buf, 0, 4)
            bb.putShort(16, sequenceNumber.toShort())
            bb.putShort(18, hardLinkCount.toShort())
            bb.putShort(20, 56) // attrs_offset
            bb.putShort(22, flags.toShort())
            bb.putInt(28, MFT_RECORD_SIZE) // bytes_allocated
            bb.putLong(32, 0L) // base_file_record
            bb.putInt(44, recordNumber.toInt())
        }

        fun addResident(type: Int, value: ByteArray, name: String? = null, indexed: Boolean = false): MftRecordBuilder {
            val nameBytes = name?.toByteArray(Charsets.UTF_16LE) ?: ByteArray(0)
            val valOffset = (24 + nameBytes.size + 7) and 7.inv()
            val attrLen = (valOffset + value.size + 7) and 7.inv()
            check(pos + attrLen + 8 <= MFT_RECORD_SIZE) {
                "MFT kaydı #$recordNumber taşma (type=0x${type.toString(16)}, pos=$pos, attrLen=$attrLen)"
            }
            bb.putInt(pos + 0, type)
            bb.putInt(pos + 4, attrLen)
            buf[pos + 8] = 0 // Resident
            buf[pos + 9] = (name?.length ?: 0).toByte()
            bb.putShort(pos + 10, if (nameBytes.isNotEmpty()) 24 else 0)
            bb.putShort(pos + 12, 0) // flags
            bb.putShort(pos + 14, (nextAttrId++).toShort())
            bb.putInt(pos + 16, value.size)
            bb.putShort(pos + 20, valOffset.toShort())
            buf[pos + 22] = if (indexed) 1 else 0
            if (nameBytes.isNotEmpty()) {
                System.arraycopy(nameBytes, 0, buf, pos + 24, nameBytes.size)
            }
            if (value.isNotEmpty()) {
                System.arraycopy(value, 0, buf, pos + valOffset, value.size)
            }
            pos += attrLen
            return this
        }

        fun addNonResident(
            type: Int,
            runs: List<DataRun>,
            dataSize: Long,
            allocatedSize: Long,
            initializedSize: Long = dataSize,
            name: String? = null
        ): MftRecordBuilder {
            val nameBytes = name?.toByteArray(Charsets.UTF_16LE) ?: ByteArray(0)
            val encodedRuns = encodeDataRuns(runs)
            val totalClusters = runs.sumOf { it.lengthClusters }
            val highestVcn = if (totalClusters > 0L) totalClusters - 1L else -1L
            val runsOffset = (64 + nameBytes.size + 7) and 7.inv()
            val attrLen = (runsOffset + encodedRuns.size + 7) and 7.inv()
            check(pos + attrLen + 8 <= MFT_RECORD_SIZE) {
                "MFT kaydı #$recordNumber non-resident taşma (type=0x${type.toString(16)})"
            }
            bb.putInt(pos + 0, type)
            bb.putInt(pos + 4, attrLen)
            buf[pos + 8] = 1 // Non-resident
            buf[pos + 9] = (name?.length ?: 0).toByte()
            bb.putShort(pos + 10, if (nameBytes.isNotEmpty()) 64 else 0)
            bb.putShort(pos + 12, 0) // flags
            bb.putShort(pos + 14, (nextAttrId++).toShort())
            bb.putLong(pos + 16, 0L) // lowestVcn
            bb.putLong(pos + 24, highestVcn)
            bb.putShort(pos + 32, runsOffset.toShort())
            bb.putShort(pos + 34, 0) // compressionUnit
            bb.putLong(pos + 40, allocatedSize)
            bb.putLong(pos + 48, dataSize)
            bb.putLong(pos + 56, initializedSize)
            if (nameBytes.isNotEmpty()) {
                System.arraycopy(nameBytes, 0, buf, pos + 64, nameBytes.size)
            }
            System.arraycopy(encodedRuns, 0, buf, pos + runsOffset, encodedRuns.size)
            pos += attrLen
            return this
        }

        fun build(): ByteArray {
            bb.putInt(pos, -1) // 0xFFFFFFFF end-of-attributes marker
            pos += 4
            val usedAligned = (pos + 7) and 7.inv()
            bb.putInt(24, usedAligned) // bytes_in_use
            bb.putShort(40, nextAttrId.toShort())
            applyUsaFixup(buf, usaOffset = 48, usn = 1)
            return buf
        }
    }

    /**
     * Builds the 12 core NTFS 3.1 system MFT records (0..11) + 12 reserved empty records (12..23).
     * Callers provide exact LCNs and sizes computed by their allocator.
     */
    data class SystemVolumeLayout(
        val clusterBytes: Int,
        val totalVolumeClusters: Long,
        val mftStartLcn: Long,
        val mftTotalBytes: Long,
        val mftAllocatedBytes: Long,
        val mftBitmapBytes: ByteArray,
        val mftMirrStartLcn: Long,
        val logFileStartLcn: Long,
        val logFileBytes: Long,
        val attrDefStartLcn: Long,
        val attrDefBytes: ByteArray,
        val bitmapStartLcn: Long,
        val bitmapTotalBytes: Long,
        val badClusStartLcn: Long,
        val secureStartLcn: Long,
        val securePayload: SecurePayload,
        val upCaseStartLcn: Long,
        val upCaseBytes: ByteArray,
        val rootIndex: BuiltDirectoryIndex,
        val rootIndxStartLcn: Long,
        val volumeLabel: String,
        val fileTime: Long
    )

    fun buildSystemMftRecords(layout: SystemVolumeLayout): ByteArray {
        val cb = layout.clusterBytes.toLong()
        fun alloc(size: Long): Long = ((size + cb - 1L) / cb) * cb
        fun clusters(size: Long): Long = ((size + cb - 1L) / cb).coerceAtLeast(1L)

        val out = ByteArray((SYSTEM_RECORDS_COUNT * MFT_RECORD_SIZE).toInt())
        fun put(recNum: Long, data: ByteArray) {
            System.arraycopy(data, 0, out, (recNum * MFT_RECORD_SIZE).toInt(), MFT_RECORD_SIZE)
        }
        val rootRef = fileReference(ROOT_MFT_RECORD, sequenceForSystemRecord(ROOT_MFT_RECORD))
        val sysAttr = FILE_ATTR_HIDDEN or FILE_ATTR_SYSTEM

        // #0: $MFT
        val mftRec = MftRecordBuilder(0, sequenceForSystemRecord(0), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$MFT", NS_WIN32_AND_DOS, sysAttr, layout.mftTotalBytes, layout.mftAllocatedBytes, layout.fileTime),
                indexed = true
            )
            .addNonResident(
                ATTR_DATA,
                listOf(DataRun(layout.mftStartLcn, clusters(layout.mftAllocatedBytes))),
                dataSize = layout.mftTotalBytes,
                allocatedSize = layout.mftAllocatedBytes
            )
            .addResident(ATTR_BITMAP, layout.mftBitmapBytes)
            .build()
        put(0, mftRec)

        // #1: $MFTMirr (first 4 MFT records = 4096 bytes)
        val mirrSize = 4L * MFT_RECORD_SIZE
        val mirrAlloc = alloc(mirrSize)
        val mirrRec = MftRecordBuilder(1, sequenceForSystemRecord(1), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$MFTMirr", NS_WIN32_AND_DOS, sysAttr, mirrSize, mirrAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(layout.mftMirrStartLcn, clusters(mirrAlloc))), mirrSize, mirrAlloc)
            .build()
        put(1, mirrRec)

        // #2: $LogFile
        val logAlloc = alloc(layout.logFileBytes)
        val logRec = MftRecordBuilder(2, sequenceForSystemRecord(2), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$LogFile", NS_WIN32_AND_DOS, sysAttr, layout.logFileBytes, logAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(layout.logFileStartLcn, clusters(logAlloc))), layout.logFileBytes, logAlloc)
            .build()
        put(2, logRec)

        // #3: $Volume
        val volRec = MftRecordBuilder(3, sequenceForSystemRecord(3), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$Volume", NS_WIN32_AND_DOS, sysAttr, 0L, 0L, layout.fileTime),
                indexed = true
            )
            .addResident(ATTR_VOLUME_NAME, layout.volumeLabel.take(32).toByteArray(Charsets.UTF_16LE))
            .addResident(ATTR_VOLUME_INFO, encodeVolumeInfo(3, 1, 0))
            .addResident(ATTR_DATA, ByteArray(0))
            .build()
        put(3, volRec)

        // #4: $AttrDef
        val attrDefLen = layout.attrDefBytes.size.toLong()
        val attrDefAlloc = alloc(attrDefLen)
        val attrDefRec = MftRecordBuilder(4, sequenceForSystemRecord(4), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$AttrDef", NS_WIN32_AND_DOS, sysAttr, attrDefLen, attrDefAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(layout.attrDefStartLcn, clusters(attrDefAlloc))), attrDefLen, attrDefAlloc)
            .build()
        put(4, attrDefRec)

        // #5: Root Directory (".")
        val rootBuilder = MftRecordBuilder(ROOT_MFT_RECORD, sequenceForSystemRecord(ROOT_MFT_RECORD), MFT_FLAG_IN_USE or MFT_FLAG_DIRECTORY)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, DEFAULT_SECURITY_ID))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, ".", NS_WIN32_AND_DOS, FILE_ATTR_INDEX_VIEW or sysAttr, 0L, 0L, layout.fileTime),
                indexed = true
            )
            .addResident(ATTR_INDEX_ROOT, layout.rootIndex.indexRootBytes, name = "\$I30")
        if (layout.rootIndex.indxBlocks.isNotEmpty()) {
            val indxLen = layout.rootIndex.indxBlocks.size.toLong()
            val indxAlloc = alloc(indxLen)
            rootBuilder
                .addNonResident(
                    ATTR_INDEX_ALLOCATION,
                    listOf(DataRun(layout.rootIndxStartLcn, clusters(indxAlloc))),
                    dataSize = indxLen,
                    allocatedSize = indxAlloc,
                    name = "\$I30"
                )
                .addResident(ATTR_BITMAP, layout.rootIndex.bitmapBytes, name = "\$I30")
        }
        put(ROOT_MFT_RECORD, rootBuilder.build())

        // #6: $Bitmap
        val bmpAlloc = alloc(layout.bitmapTotalBytes)
        val bmpRec = MftRecordBuilder(6, sequenceForSystemRecord(6), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$Bitmap", NS_WIN32_AND_DOS, sysAttr, layout.bitmapTotalBytes, bmpAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(layout.bitmapStartLcn, clusters(bmpAlloc))), layout.bitmapTotalBytes, bmpAlloc)
            .build()
        put(6, bmpRec)

        // #7: $Boot (always LCN 0, 8192 bytes)
        val bootLen = 8192L
        val bootAlloc = alloc(bootLen)
        val bootRec = MftRecordBuilder(7, sequenceForSystemRecord(7), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$Boot", NS_WIN32_AND_DOS, sysAttr, bootLen, bootAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(0L, clusters(bootAlloc))), bootLen, bootAlloc)
            .build()
        put(7, bootRec)

        // #8: $BadClus (unnamed empty + sparse "$Bad" covering full volume)
        val totalVolBytes = layout.totalVolumeClusters * cb
        val badRec = MftRecordBuilder(8, sequenceForSystemRecord(8), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$BadClus", NS_WIN32_AND_DOS, sysAttr, 0L, 0L, layout.fileTime),
                indexed = true
            )
            .addResident(ATTR_DATA, ByteArray(0))
            .addNonResident(
                ATTR_DATA,
                listOf(DataRun(-1L, layout.totalVolumeClusters)),
                dataSize = totalVolBytes,
                allocatedSize = totalVolBytes,
                initializedSize = 0L,
                name = "\$Bad"
            )
            .build()
        put(8, badRec)

        // #9: $Secure ($SDS non-resident + $SII & $SDH resident index roots)
        val sdsLen = layout.securePayload.sdsBytes.size.toLong()
        val sdsAlloc = alloc(sdsLen)
        val secRec = MftRecordBuilder(9, sequenceForSystemRecord(9), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$Secure", NS_WIN32_AND_DOS, sysAttr, 0L, 0L, layout.fileTime),
                indexed = true
            )
            .addNonResident(
                ATTR_DATA,
                listOf(DataRun(layout.secureStartLcn, clusters(sdsAlloc))),
                dataSize = sdsLen,
                allocatedSize = sdsAlloc,
                name = "\$SDS"
            )
            .addResident(ATTR_INDEX_ROOT, layout.securePayload.sdhIndexRoot, name = "\$SDH")
            .addResident(ATTR_INDEX_ROOT, layout.securePayload.siiIndexRoot, name = "\$SII")
            .build()
        put(9, secRec)

        // #10: $UpCase
        val upLen = layout.upCaseBytes.size.toLong()
        val upAlloc = alloc(upLen)
        val upRec = MftRecordBuilder(10, sequenceForSystemRecord(10), MFT_FLAG_IN_USE)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, 0))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$UpCase", NS_WIN32_AND_DOS, sysAttr, upLen, upAlloc, layout.fileTime),
                indexed = true
            )
            .addNonResident(ATTR_DATA, listOf(DataRun(layout.upCaseStartLcn, clusters(upAlloc))), upLen, upAlloc)
            .build()
        put(10, upRec)

        // #11: $Extend (empty directory)
        val emptyIndex = buildSmallIndexRoot(ATTR_FILE_NAME, COLLATION_FILENAME, INDX_BLOCK_SIZE, emptyList()).also {
            it[12] = if (cb <= INDX_BLOCK_SIZE) (INDX_BLOCK_SIZE / cb).toByte() else 0xF4.toByte()
        }
        val extRec = MftRecordBuilder(11, sequenceForSystemRecord(11), MFT_FLAG_IN_USE or MFT_FLAG_DIRECTORY)
            .addResident(ATTR_STANDARD_INFO, encodeStandardInfo(layout.fileTime, sysAttr, DEFAULT_SECURITY_ID))
            .addResident(
                ATTR_FILE_NAME,
                encodeFileNameAttrValue(rootRef, "\$Extend", NS_WIN32_AND_DOS, FILE_ATTR_INDEX_VIEW or sysAttr, 0L, 0L, layout.fileTime),
                indexed = true
            )
            .addResident(ATTR_INDEX_ROOT, emptyIndex, name = "\$I30")
            .build()
        put(11, extRec)

        // #12..23: reserved zeroed records (flags = 0x0000)
        // Already zero-initialized by ByteArray allocation.
        return out
    }

    /**
     * Returns the 11 named core NTFS system metadata directory entries that live in Root Directory (record #5).
     * Note: NTFS does NOT store `.` or `..` inside a directory's `$I30` index.
     */
    fun buildRootSystemDirItems(
        fileTime: Long,
        mftBytes: Long,
        mftMirrBytes: Long,
        logFileBytes: Long,
        attrDefBytes: Long,
        bitmapBytes: Long,
        upCaseBytes: Long,
        clusterBytes: Int = 4096,
        mftAllocatedBytes: Long = mftBytes
    ): List<DirIndexItem> {
        val cb = clusterBytes.toLong()
        fun alloc(size: Long): Long = if (size <= 0L) 0L else ((size + cb - 1L) / cb) * cb
        val rootRef = ROOT_MFT_RECORD
        val rootSeq = sequenceForSystemRecord(ROOT_MFT_RECORD)
        val sysAttr = FILE_ATTR_HIDDEN or FILE_ATTR_SYSTEM
        fun item(
            rec: Long,
            name: String,
            size: Long,
            allocatedSize: Long = alloc(size),
            isDir: Boolean = false
        ) = DirIndexItem(
            mftRecord = rec,
            sequenceNumber = sequenceForSystemRecord(rec),
            parentMftRecord = rootRef,
            parentSequenceNumber = rootSeq,
            name = name,
            namespace = NS_WIN32_AND_DOS,
            fileAttrs = if (isDir) (FILE_ATTR_INDEX_VIEW or sysAttr) else sysAttr,
            dataSize = size,
            allocatedSize = allocatedSize,
            fileTime = fileTime
        )
        return listOf(
            item(0, "\$MFT", mftBytes, allocatedSize = alloc(mftAllocatedBytes)),
            item(1, "\$MFTMirr", mftMirrBytes),
            item(2, "\$LogFile", logFileBytes),
            item(3, "\$Volume", 0L, allocatedSize = 0L),
            item(4, "\$AttrDef", attrDefBytes),
            item(6, "\$Bitmap", bitmapBytes),
            item(7, "\$Boot", 8192L),
            item(8, "\$BadClus", 0L, allocatedSize = 0L),
            item(9, "\$Secure", 0L, allocatedSize = 0L),
            item(10, "\$UpCase", upCaseBytes),
            item(11, "\$Extend", 0L, allocatedSize = 0L, isDir = true)
        )
    }
}
