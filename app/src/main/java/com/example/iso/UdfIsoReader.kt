package com.example.iso

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.Charset

/**
 * Random-access UDF (ECMA-167 / OSTA 1.02–2.60) and ISO 9660 (+ Joliet UTF-16BE) file tree reader.
 * Supports reading multi-gigabyte Windows 10/11 installation ISOs (created by OSCDIMG) directly
 * from a seekable [FileChannel] without unpacking them to phone storage first.
 */
class UdfIsoReader(
    private val channel: FileChannel,
    private val sectorSize: Int = 2048
) : Closeable {

    data class Extent(
        val byteOffset: Long,
        val length: Long,
        val isSparseZero: Boolean = false
    )

    data class IsoFileEntry(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val extents: List<Extent> = emptyList(),
        val inlineData: ByteArray? = null,
        val children: MutableList<IsoFileEntry> = mutableListOf()
    )

    private data class PartitionInfo(
        val number: Int,
        val startSector: Long,
        val lengthSectors: Long
    )

    private data class LongAd(
        val length: Long,
        val extentType: Int,
        val blockNum: Long,
        val partitionRef: Int
    )

    val fsType: String
    val volumeLabel: String
    val root: IsoFileEntry
    var udfFailureReason: String? = null
        private set

    init {
        val parsed = tryParseUdf() ?: run {
            tryParseIso9660()
        } ?: throw IOException(
            buildString {
                append("Desteklenen bir UDF veya ISO 9660 dosya sistemi bulunamadı.")
                udfFailureReason?.let { append(" (UDF: $it)") }
            }
        )
        fsType = parsed.first
        volumeLabel = parsed.second
        root = parsed.third
    }

    fun flattenFiles(): List<IsoFileEntry> {
        val result = mutableListOf<IsoFileEntry>()
        fun walk(node: IsoFileEntry) {
            for (child in node.children) {
                if (child.isDirectory) {
                    walk(child)
                } else {
                    result.add(child)
                }
            }
        }
        walk(root)
        return result
    }

    fun totalFileBytes(): Long = flattenFiles().sumOf { it.size }

    fun readEntryRange(entry: IsoFileEntry, fileOffset: Long, outBuf: ByteArray, outOffset: Int, len: Int): Int {
        if (fileOffset >= entry.size || len <= 0) return 0
        val toRead = len.toLong().coerceAtMost(entry.size - fileOffset).toInt()

        val inline = entry.inlineData
        if (inline != null) {
            System.arraycopy(inline, fileOffset.toInt(), outBuf, outOffset, toRead)
            return toRead
        }

        var remaining = toRead
        var destPos = outOffset
        var curPos = 0L
        var targetPos = fileOffset

        for (ext in entry.extents) {
            if (remaining <= 0) break
            val extEnd = curPos + ext.length
            if (targetPos < extEnd) {
                val offsetInExt = targetPos - curPos
                val avail = (extEnd - targetPos).coerceAtMost(remaining.toLong()).toInt()
                if (ext.isSparseZero) {
                    java.util.Arrays.fill(outBuf, destPos, destPos + avail, 0.toByte())
                } else {
                    readFullyAt(ext.byteOffset + offsetInExt, outBuf, destPos, avail)
                }
                destPos += avail
                targetPos += avail
                remaining -= avail
            }
            curPos = extEnd
        }
        return toRead - remaining
    }

    fun streamEntry(entry: IsoFileEntry, chunkBuffer: ByteArray, onChunk: (ByteArray, Int) -> Unit) {
        val inline = entry.inlineData
        if (inline != null) {
            var pos = 0
            while (pos < inline.size) {
                val n = chunkBuffer.size.coerceAtMost(inline.size - pos)
                System.arraycopy(inline, pos, chunkBuffer, 0, n)
                onChunk(chunkBuffer, n)
                pos += n
            }
            return
        }

        var remainingFile = entry.size
        for (ext in entry.extents) {
            if (remainingFile <= 0L) break
            var extRemaining = ext.length.coerceAtMost(remainingFile)
            var extPos = ext.byteOffset
            while (extRemaining > 0L) {
                val n = chunkBuffer.size.toLong().coerceAtMost(extRemaining).toInt()
                if (ext.isSparseZero) {
                    java.util.Arrays.fill(chunkBuffer, 0, n, 0.toByte())
                } else {
                    readFullyAt(extPos, chunkBuffer, 0, n)
                }
                onChunk(chunkBuffer, n)
                extPos += n
                extRemaining -= n
                remainingFile -= n
            }
        }
        if (remainingFile > 0L) {
            throw IOException("ISO dosya verisi eksik (${entry.path}): $remainingFile bayt okunamadı.")
        }
    }

    // -------------------------------------------------------------------------
    // UDF (ECMA-167) Parser
    // -------------------------------------------------------------------------

    private fun tryParseUdf(): Triple<String, String, IsoFileEntry>? {
        val fileSize = channel.size()
        if (fileSize < 257L * sectorSize) {
            udfFailureReason = "Dosya boyutu UDF için çok küçük ($fileSize B)"
            return null
        }

        // Verify Volume Recognition Sequence contains NSR02 or NSR03
        var hasNsr = false
        val secBuf = ByteArray(sectorSize)
        val maxVrsSector = 64.coerceAtMost(((fileSize / sectorSize) - 1L).toInt())
        for (sector in 16..maxVrsSector) {
            readFullyAt(sector.toLong() * sectorSize, secBuf, 0, sectorSize)
            val id = String(secBuf, 1, 5, Charsets.US_ASCII)
            if (id == "NSR02" || id == "NSR03") {
                hasNsr = true
                break
            }
            if (id == "TEA01") break
        }
        if (!hasNsr) {
            udfFailureReason = "NSR02/NSR03 imzası bulunamadı"
            return null
        }

        // Read Anchor Volume Descriptor Pointer (AVDP) at sector 256 (fallback: last sector or last-256)
        val lastSector = (fileSize / sectorSize) - 1L
        val avdpSector = readUdfSectorIfTag(256L, 2)
            ?: readUdfSectorIfTag(lastSector, 2)
            ?: readUdfSectorIfTag((lastSector - 256L).coerceAtLeast(0L), 2)
            ?: run {
                udfFailureReason = "AVDP (Tag 2) bulunamadı"
                return null
            }
        val avdpBb = ByteBuffer.wrap(avdpSector).order(ByteOrder.LITTLE_ENDIAN)
        val mainVdsLen = avdpBb.getInt(16).toLong() and 0xFFFFFFFFL
        val mainVdsLoc = avdpBb.getInt(20).toLong() and 0xFFFFFFFFL
        val mainVdsSectors = ((mainVdsLen + sectorSize - 1) / sectorSize).toInt().coerceIn(1, 64)

        var blockSize = sectorSize
        val partitions = mutableListOf<PartitionInfo>()
        var fsdLongAd: LongAd? = null
        var volId = ""

        for (i in 0 until mainVdsSectors) {
            val buf = readSector(mainVdsLoc + i)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val tagId = bb.getShort(0).toInt() and 0xFFFF
            if (tagId == 8) break // Terminating Descriptor
            when (tagId) {
                1 -> { // Primary Volume Descriptor
                    volId = decodeDstring(buf, 24, 32).ifBlank { volId }
                }
                5 -> { // Partition Descriptor
                    val partNum = bb.getShort(22).toInt() and 0xFFFF
                    val startLoc = bb.getInt(188).toLong() and 0xFFFFFFFFL
                    val length = bb.getInt(192).toLong() and 0xFFFFFFFFL
                    partitions.add(PartitionInfo(partNum, startLoc, length))
                }
                6 -> { // Logical Volume Descriptor
                    val lBs = bb.getInt(212)
                    if (lBs in 512..8192) blockSize = lBs
                    val lvId = decodeDstring(buf, 84, 128)
                    if (lvId.isNotBlank()) volId = lvId
                    // LogicalVolumeContentsUse (16 bytes at offset 248) holds the FileSetDescriptor long_ad
                    fsdLongAd = parseLongAd(buf, 248)
                }
            }
        }

        val part = partitions.firstOrNull() ?: run {
            udfFailureReason = "UDF Partition Descriptor bulunamadı"
            return null
        }
        val fsdAd = fsdLongAd ?: run {
            udfFailureReason = "UDF LVD / FSD adresi bulunamadı"
            return null
        }

        val fsdPartition = findPartition(partitions, fsdAd.partitionRef, part)
        val fsdBuf = readUdfBlock(fsdPartition, blockSize, fsdAd.blockNum)
        val fsdTag = ByteBuffer.wrap(fsdBuf).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
        if (fsdTag != 256) {
            udfFailureReason = "FSD tag geçersiz ($fsdTag, blok=${fsdAd.blockNum})"
            return null
        }

        val rootIcb = parseLongAd(fsdBuf, 400)
        val rootNode = readUdfNode(
            partitions = partitions,
            defaultPart = fsdPartition,
            blockSize = blockSize,
            icb = rootIcb,
            name = "",
            path = "",
            expectDir = true,
            depth = 0
        ) ?: run {
            udfFailureReason = "UDF kök dizin düğümü okunamadı (blok=${rootIcb.blockNum})"
            return null
        }

        return Triple("UDF", volId.ifBlank { "WINDOWS" }, rootNode)
    }

    private fun readUdfNode(
        partitions: List<PartitionInfo>,
        defaultPart: PartitionInfo,
        blockSize: Int,
        icb: LongAd,
        name: String,
        path: String,
        expectDir: Boolean,
        depth: Int
    ): IsoFileEntry? {
        if (depth > 32) return null
        val nodePart = findPartition(partitions, icb.partitionRef, defaultPart)
        val buf = readUdfBlock(nodePart, blockSize, icb.blockNum)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val tagId = bb.getShort(0).toInt() and 0xFFFF
        if (tagId != 261 && tagId != 266) return null // File Entry or Extended File Entry

        val isExtended = tagId == 266
        val icbFlags = bb.getShort(34).toInt() and 0xFFFF
        val allocType = icbFlags and 0x07
        val infoLen = bb.getLong(56)
        val eaLen = bb.getInt(if (isExtended) 208 else 168).toLong() and 0xFFFFFFFFL
        val adLen = bb.getInt(if (isExtended) 212 else 172).toLong() and 0xFFFFFFFFL
        val adStart = (if (isExtended) 216 else 176) + eaLen.toInt()
        if (adStart < 0 || adStart + adLen > buf.size) {
            return null
        }

        val entry = when (allocType) {
            3 -> { // Inline data embedded in AD area
                val dataLen = infoLen.coerceAtMost(adLen).toInt().coerceAtLeast(0)
                val inline = ByteArray(dataLen)
                System.arraycopy(buf, adStart, inline, 0, dataLen)
                IsoFileEntry(name = name, path = path, isDirectory = expectDir, size = infoLen, inlineData = inline)
            }
            0 -> { // Short ADs
                val extents = parseShortAdList(buf, adStart, adLen.toInt(), nodePart, blockSize)
                IsoFileEntry(name = name, path = path, isDirectory = expectDir, size = infoLen, extents = extents)
            }
            1 -> { // Long ADs
                val extents = parseLongAdList(buf, adStart, adLen.toInt(), partitions, nodePart, blockSize)
                IsoFileEntry(name = name, path = path, isDirectory = expectDir, size = infoLen, extents = extents)
            }
            2 -> { // Extended ADs (ECMA-167 14.14.3, 20 bytes each)
                val extents = parseExtAdList(buf, adStart, adLen.toInt(), partitions, nodePart, blockSize)
                IsoFileEntry(name = name, path = path, isDirectory = expectDir, size = infoLen, extents = extents)
            }
            else -> throw IOException("Desteklenmeyen UDF tahsis türü ($allocType): $path")
        }

        if (expectDir && infoLen > 0L && infoLen <= 32L * 1024L * 1024L) {
            val dirBytes = ByteArray(infoLen.toInt())
            val read = readEntryRange(entry, 0L, dirBytes, 0, dirBytes.size)
            parseUdfDirectory(partitions, nodePart, blockSize, dirBytes, read, path, entry.children, depth + 1)
        }

        return entry
    }

    private fun parseUdfDirectory(
        partitions: List<PartitionInfo>,
        defaultPart: PartitionInfo,
        blockSize: Int,
        dirBytes: ByteArray,
        totalBytes: Int,
        parentPath: String,
        outChildren: MutableList<IsoFileEntry>,
        depth: Int
    ) {
        val dirBb = ByteBuffer.wrap(dirBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos + 38 <= totalBytes) {
            val tagId = dirBb.getShort(pos).toInt() and 0xFFFF
            if (tagId != 257) break // File Identifier Descriptor
            val characteristics = dirBytes[pos + 18].toInt() and 0xFF
            val fiLen = dirBytes[pos + 19].toInt() and 0xFF
            val childIcb = parseLongAd(dirBytes, pos + 20)
            val iuLen = dirBb.getShort(pos + 36).toInt() and 0xFFFF
            val fiStart = pos + 38 + iuLen
            val recordLen = ((38 + iuLen + fiLen + 3) / 4) * 4
            if (pos + recordLen > totalBytes) break

            val isDeleted = (characteristics and 0x04) != 0
            val isParent = (characteristics and 0x08) != 0
            val isDir = (characteristics and 0x02) != 0

            if (!isDeleted && !isParent && fiLen > 0 && fiStart + fiLen <= totalBytes) {
                val childName = decodeOstaUnicode(dirBytes, fiStart, fiLen)
                if (childName.isNotBlank() && childName != "." && childName != "..") {
                    val childPath = if (parentPath.isEmpty()) childName else "$parentPath/$childName"
                    val childNode = readUdfNode(
                        partitions = partitions,
                        defaultPart = defaultPart,
                        blockSize = blockSize,
                        icb = childIcb,
                        name = childName,
                        path = childPath,
                        expectDir = isDir,
                        depth = depth
                    )
                    if (childNode != null) {
                        outChildren.add(childNode)
                    }
                }
            }
            pos += recordLen
        }
    }

    private fun findPartition(
        partitions: List<PartitionInfo>,
        partRef: Int,
        defaultPart: PartitionInfo
    ): PartitionInfo = partitions.firstOrNull { it.number == partRef } ?: defaultPart

    private fun parseShortAdList(
        buf: ByteArray,
        start: Int,
        len: Int,
        part: PartitionInfo,
        blockSize: Int,
        chainDepth: Int = 0
    ): List<Extent> {
        if (chainDepth > 64) {
            throw IOException("UDF short_ad devam zinciri çok derin.")
        }
        val result = mutableListOf<Extent>()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var pos = start
        val end = start + len
        while (pos + 8 <= end) {
            val rawLen = bb.getInt(pos).toLong() and 0xFFFFFFFFL
            val extType = ((rawLen ushr 30) and 0x03L).toInt()
            val extLen = rawLen and 0x3FFFFFFFL
            val extPos = bb.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            if (extLen == 0L) break
            if (extType == 3) {
                // Continuation extent (Allocation Extent Descriptor tag 258)
                val nextBuf = readUdfBlock(part, blockSize, extPos)
                val nextBb = ByteBuffer.wrap(nextBuf).order(ByteOrder.LITTLE_ENDIAN)
                val nextTag = nextBb.getShort(0).toInt() and 0xFFFF
                if (nextTag != 258) {
                    throw IOException("Geçersiz UDF AED etiketi ($nextTag, blok=$extPos).")
                }
                val nextLen = nextBb.getInt(20).toLong() and 0xFFFFFFFFL
                if (nextLen > 0L && 24L + nextLen <= nextBuf.size.toLong()) {
                    result.addAll(parseShortAdList(nextBuf, 24, nextLen.toInt(), part, blockSize, chainDepth + 1))
                }
                break
            } else {
                val byteOffset = (part.startSector + extPos) * blockSize.toLong()
                result.add(
                    Extent(
                        byteOffset = byteOffset,
                        length = extLen,
                        isSparseZero = (extType == 1 || extType == 2)
                    )
                )
            }
            pos += 8
        }
        return result
    }

    private fun parseLongAdList(
        buf: ByteArray,
        start: Int,
        len: Int,
        partitions: List<PartitionInfo>,
        defaultPart: PartitionInfo,
        blockSize: Int,
        chainDepth: Int = 0
    ): List<Extent> {
        if (chainDepth > 64) {
            throw IOException("UDF long_ad devam zinciri çok derin.")
        }
        val result = mutableListOf<Extent>()
        var pos = start
        val end = start + len
        while (pos + 16 <= end) {
            val ad = parseLongAd(buf, pos)
            if (ad.length == 0L) break
            val adPart = findPartition(partitions, ad.partitionRef, defaultPart)
            if (ad.extentType == 3) {
                val nextBuf = readUdfBlock(adPart, blockSize, ad.blockNum)
                val nextBb = ByteBuffer.wrap(nextBuf).order(ByteOrder.LITTLE_ENDIAN)
                val nextTag = nextBb.getShort(0).toInt() and 0xFFFF
                if (nextTag != 258) {
                    throw IOException("Geçersiz UDF AED etiketi ($nextTag, blok=${ad.blockNum}).")
                }
                val nextLen = nextBb.getInt(20).toLong() and 0xFFFFFFFFL
                if (nextLen > 0L && 24L + nextLen <= nextBuf.size.toLong()) {
                    result.addAll(parseLongAdList(nextBuf, 24, nextLen.toInt(), partitions, defaultPart, blockSize, chainDepth + 1))
                }
                break
            } else {
                val byteOffset = (adPart.startSector + ad.blockNum) * blockSize.toLong()
                result.add(
                    Extent(
                        byteOffset = byteOffset,
                        length = ad.length,
                        isSparseZero = (ad.extentType == 1 || ad.extentType == 2)
                    )
                )
            }
            pos += 16
        }
        return result
    }

    private fun parseExtAdList(
        buf: ByteArray,
        start: Int,
        len: Int,
        partitions: List<PartitionInfo>,
        defaultPart: PartitionInfo,
        blockSize: Int,
        chainDepth: Int = 0
    ): List<Extent> {
        if (chainDepth > 64) {
            throw IOException("UDF ext_ad devam zinciri çok derin.")
        }
        val result = mutableListOf<Extent>()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var pos = start
        val end = start + len
        while (pos + 20 <= end) {
            val rawLen = bb.getInt(pos).toLong() and 0xFFFFFFFFL
            val extType = ((rawLen ushr 30) and 0x03L).toInt()
            val extLen = rawLen and 0x3FFFFFFFL
            val blockNum = bb.getInt(pos + 12).toLong() and 0xFFFFFFFFL
            val partRef = bb.getShort(pos + 16).toInt() and 0xFFFF
            if (extLen == 0L) break
            val adPart = findPartition(partitions, partRef, defaultPart)
            if (extType == 3) {
                val nextBuf = readUdfBlock(adPart, blockSize, blockNum)
                val nextBb = ByteBuffer.wrap(nextBuf).order(ByteOrder.LITTLE_ENDIAN)
                val nextTag = nextBb.getShort(0).toInt() and 0xFFFF
                if (nextTag != 258) {
                    throw IOException("Geçersiz UDF AED etiketi ($nextTag, blok=$blockNum).")
                }
                val nextLen = nextBb.getInt(20).toLong() and 0xFFFFFFFFL
                if (nextLen > 0L && 24L + nextLen <= nextBuf.size.toLong()) {
                    result.addAll(parseExtAdList(nextBuf, 24, nextLen.toInt(), partitions, defaultPart, blockSize, chainDepth + 1))
                }
                break
            } else {
                val byteOffset = (adPart.startSector + blockNum) * blockSize.toLong()
                result.add(
                    Extent(
                        byteOffset = byteOffset,
                        length = extLen,
                        isSparseZero = (extType == 1 || extType == 2)
                    )
                )
            }
            pos += 20
        }
        return result
    }

    private fun parseLongAd(buf: ByteArray, offset: Int): LongAd {
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val rawLen = bb.getInt(offset).toLong() and 0xFFFFFFFFL
        val extType = ((rawLen ushr 30) and 0x03L).toInt()
        val extLen = rawLen and 0x3FFFFFFFL
        val blockNum = bb.getInt(offset + 4).toLong() and 0xFFFFFFFFL
        val partRef = bb.getShort(offset + 8).toInt() and 0xFFFF
        return LongAd(extLen, extType, blockNum, partRef)
    }

    private fun readUdfSectorIfTag(sector: Long, expectedTag: Int): ByteArray? {
        return runCatching {
            val buf = readSector(sector)
            val tag = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
            if (tag == expectedTag) buf else null
        }.getOrNull()
    }

    private fun readUdfBlock(part: PartitionInfo, blockSize: Int, blockNum: Long): ByteArray {
        val buf = ByteArray(blockSize)
        val offset = (part.startSector + blockNum) * blockSize.toLong()
        readFullyAt(offset, buf, 0, blockSize)
        return buf
    }

    // -------------------------------------------------------------------------
    // ISO 9660 (+ Joliet UTF-16BE) Fallback Parser
    // -------------------------------------------------------------------------

    private fun tryParseIso9660(): Triple<String, String, IsoFileEntry>? {
        var pvd: ByteArray? = null
        var jolietSvd: ByteArray? = null

        for (sector in 16..24) {
            val buf = runCatching { readSector(sector.toLong()) }.getOrNull() ?: break
            val sig = String(buf, 1, 5, Charsets.US_ASCII)
            if (sig != "CD001") break
            val type = buf[0].toInt() and 0xFF
            if (type == 0xFF) break
            if (type == 1 && pvd == null) pvd = buf
            if (type == 2) {
                val esc = buf.copyOfRange(88, 91)
                if (esc[0] == 0x25.toByte() && esc[1] == 0x2F.toByte() &&
                    (esc[2] == 0x40.toByte() || esc[2] == 0x43.toByte() || esc[2] == 0x45.toByte())
                ) {
                    jolietSvd = buf
                }
            }
        }

        val vd = jolietSvd ?: pvd ?: return null
        val isJoliet = jolietSvd != null
        val charset = if (isJoliet) Charsets.UTF_16BE else Charsets.ISO_8859_1
        val volLabel = String(vd, 40, 32, charset).trimEnd('\u0000', ' ')

        val rootRecOff = 156
        val bb = ByteBuffer.wrap(vd).order(ByteOrder.LITTLE_ENDIAN)
        val rootLba = bb.getInt(rootRecOff + 2).toLong() and 0xFFFFFFFFL
        val rootSize = bb.getInt(rootRecOff + 10).toLong() and 0xFFFFFFFFL

        val rootNode = IsoFileEntry(name = "", path = "", isDirectory = true, size = rootSize)
        parseIso9660Dir(rootLba, rootSize, "", isJoliet, charset, rootNode.children, 0)
        return Triple(if (isJoliet) "ISO9660+Joliet" else "ISO9660", volLabel.ifBlank { "ISO" }, rootNode)
    }

    private fun parseIso9660Dir(
        dirLba: Long,
        dirSize: Long,
        parentPath: String,
        isJoliet: Boolean,
        charset: Charset,
        outChildren: MutableList<IsoFileEntry>,
        depth: Int
    ) {
        if (depth > 32 || dirSize <= 0L || dirSize > 32L * 1024L * 1024L) return
        val buf = ByteArray(dirSize.toInt())
        readFullyAt(dirLba * sectorSize.toLong(), buf, 0, buf.size)

        val dirBb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        var pendingName: String? = null
        var pendingPath: String? = null
        var pendingSize = 0L
        var pendingExtents = mutableListOf<Extent>()

        fun flushPending() {
            val pName = pendingName ?: return
            val pPath = pendingPath ?: return
            outChildren.add(
                IsoFileEntry(
                    name = pName,
                    path = pPath,
                    isDirectory = false,
                    size = pendingSize,
                    extents = pendingExtents.toList()
                )
            )
            pendingName = null
            pendingPath = null
            pendingSize = 0L
            pendingExtents = mutableListOf()
        }

        while (pos < buf.size) {
            val recLen = buf[pos].toInt() and 0xFF
            if (recLen == 0) {
                // Skip to next 2048-byte sector boundary
                pos = ((pos / sectorSize) + 1) * sectorSize
                continue
            }
            if (pos + recLen > buf.size || recLen < 33) break

            val extentLba = dirBb.getInt(pos + 2).toLong() and 0xFFFFFFFFL
            val dataLen = dirBb.getInt(pos + 10).toLong() and 0xFFFFFFFFL
            val flags = buf[pos + 25].toInt() and 0xFF
            val nameLen = buf[pos + 32].toInt() and 0xFF
            val isDir = (flags and 0x02) != 0
            val isMultiExtent = (flags and 0x80) != 0

            if (pos + 33 + nameLen <= buf.size && nameLen > 0) {
                val isSelfOrParent = nameLen == 1 && (buf[pos + 33] == 0x00.toByte() || buf[pos + 33] == 0x01.toByte())
                if (!isSelfOrParent) {
                    var name = String(buf, pos + 33, nameLen, charset)
                    name = name.substringBefore(';').trimEnd('.')
                    if (name.isNotBlank()) {
                        val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
                        if (isDir) {
                            flushPending()
                            val dirNode = IsoFileEntry(name = name, path = path, isDirectory = true, size = dataLen)
                            parseIso9660Dir(extentLba, dataLen, path, isJoliet, charset, dirNode.children, depth + 1)
                            outChildren.add(dirNode)
                        } else {
                            val ext = Extent(extentLba * sectorSize.toLong(), dataLen)
                            if (pendingPath == path) {
                                pendingExtents.add(ext)
                                pendingSize += dataLen
                                if (!isMultiExtent) {
                                    flushPending()
                                }
                            } else {
                                flushPending()
                                if (isMultiExtent) {
                                    pendingName = name
                                    pendingPath = path
                                    pendingSize = dataLen
                                    pendingExtents.add(ext)
                                } else {
                                    outChildren.add(
                                        IsoFileEntry(
                                            name = name,
                                            path = path,
                                            isDirectory = false,
                                            size = dataLen,
                                            extents = listOf(ext)
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
            pos += recLen
        }
        flushPending()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun readSector(sector: Long): ByteArray {
        val buf = ByteArray(sectorSize)
        readFullyAt(sector * sectorSize.toLong(), buf, 0, sectorSize)
        return buf
    }

    private fun readFullyAt(byteOffset: Long, outBuf: ByteArray, outOffset: Int, length: Int) {
        var total = 0
        while (total < length) {
            val bb = ByteBuffer.wrap(outBuf, outOffset + total, length - total)
            val n = channel.read(bb, byteOffset + total)
            if (n <= 0) {
                throw IOException("ISO dosyasından beklenmeyen EOF (offset=${byteOffset + total}, len=$length)")
            }
            total += n
        }
    }

    private fun decodeDstring(buf: ByteArray, offset: Int, fieldLen: Int): String {
        val actualLen = buf[offset + fieldLen - 1].toInt() and 0xFF
        if (actualLen <= 0 || actualLen >= fieldLen) return ""
        return decodeOstaUnicode(buf, offset, actualLen)
    }

    private fun decodeOstaUnicode(buf: ByteArray, offset: Int, len: Int): String {
        if (len <= 1) return ""
        val compId = buf[offset].toInt() and 0xFF
        return when (compId) {
            8 -> String(buf, offset + 1, len - 1, Charsets.ISO_8859_1)
            16 -> String(buf, offset + 1, len - 1, Charsets.UTF_16BE)
            else -> String(buf, offset, len, Charsets.ISO_8859_1)
        }.trimEnd('\u0000')
    }

    override fun close() {
        runCatching { channel.close() }
    }
}
