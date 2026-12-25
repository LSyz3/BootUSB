package com.example.iso

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin MS-WIM v1.13 splitter (zero recompression, zero temp files on phone storage).
 * Splits a >3.9 GiB `sources/install.wim` into FAT32-compatible `install.swm`, `install2.swm`, ...
 * matching the `[MS-WIM]` / `DISM /Split-Image` layout:
 * - Every `.swm` part contains its OWN `rhOffsetTable` (only the resources stored in that part),
 *   its `usPartNumber` / `usTotalParts`, and valid `rhXmlData`.
 * - Parts 2..N carry `FLAG_HEADER_RESOURCE_ONLY` with `dwImageCount = 0` and zeroed boot metadata.
 */
object WimSplitter {

    const val WIM_HEADER_SIZE = 208
    const val LOOKUP_ENTRY_SIZE = 50
    const val FLAG_HEADER_SPANNED = 0x00000008
    const val FLAG_HEADER_RESOURCE_ONLY = 0x00000010
    const val FLAG_HEADER_METADATA_ONLY = 0x00000020
    const val RES_FLAG_FREE = 0x01
    const val RES_FLAG_METADATA = 0x02
    const val RES_FLAG_COMPRESSED = 0x04

    // Default max part size safely under FAT32's 4 GiB - 1 limit (3.6 GiB)
    const val DEFAULT_MAX_PART_BYTES = 3600L * 1024L * 1024L

    data class ResourceEntry(
        val index: Int,
        val flags: Int,
        val compressedSize: Long,
        val origOffset: Long,
        val originalSize: Long,
        val partNumber: Int,
        val refCount: Int,
        val sha1Hash: ByteArray,
        var assignedPart: Int = 1,
        var newOffset: Long = 0L
    ) {
        val isFree: Boolean get() = (flags and RES_FLAG_FREE) != 0
        val isMetadata: Boolean get() = (flags and RES_FLAG_METADATA) != 0
        val sizeAndFlags: Long get() = ((flags.toLong() and 0xFFL) shl 56) or (compressedSize and 0x00FFFFFFFFFFFFFFL)
    }

    data class SplitPartPlan(
        val partNumber: Int,          // 1-based
        val fileName: String,         // "install.swm", "install2.swm", ...
        val totalSizeBytes: Long,
        val headerBytes: ByteArray,
        val resources: List<ResourceEntry>,
        val lookupTableBytes: ByteArray,
        val xmlBytes: ByteArray
    )

    data class SplitPlan(
        val totalParts: Int,
        val parts: List<SplitPartPlan>
    )

    /**
     * Parses a WIM file directly via [reader] and computes a deterministic split plan
     * without allocating or copying file data into RAM.
     */
    fun planSplit(
        reader: UdfIsoReader,
        wimEntry: UdfIsoReader.IsoFileEntry,
        baseNameWithoutExt: String = "install",
        maxPartBytes: Long = DEFAULT_MAX_PART_BYTES
    ): SplitPlan {
        val headerBuf = ByteArray(WIM_HEADER_SIZE)
        val hdrRead = reader.readEntryRange(wimEntry, 0L, headerBuf, 0, WIM_HEADER_SIZE)
        if (hdrRead != WIM_HEADER_SIZE) {
            throw IOException("WIM başlığı okunamadı.")
        }

        val magic = String(headerBuf, 0, 8, Charsets.US_ASCII)
        if (magic != "MSWIM\u0000\u0000\u0000") {
            throw IOException("Geçersiz WIM imzası: '$magic'")
        }

        val hb = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN)
        val origFlags = hb.getInt(16)
        val origPartNum = hb.getShort(40).toInt() and 0xFFFF
        val origTotalParts = hb.getShort(42).toInt() and 0xFFFF
        if (origTotalParts > 1 || origPartNum > 1) {
            throw IOException("Bu WIM dosyası zaten bölünmüş durumda.")
        }

        val offsetTableFlags = (hb.getLong(48) ushr 56).toInt() and 0xFF
        val offsetTableSize = hb.getLong(48) and 0x00FFFFFFFFFFFFFFL
        val offsetTableOffset = hb.getLong(56)
        if ((offsetTableFlags and RES_FLAG_COMPRESSED) != 0) {
            throw IOException("Sıkıştırılmış WIM kaynak tablosu desteklenmiyor. Ventoy / SAF modunu kullanın.")
        }
        if (offsetTableSize <= 0L || offsetTableSize % LOOKUP_ENTRY_SIZE != 0L || offsetTableSize > 64L * 1024L * 1024L) {
            throw IOException("Geçersiz WIM kaynak tablosu boyutu: $offsetTableSize bayt.")
        }

        val xmlFlags = (hb.getLong(72) ushr 56).toInt() and 0xFF
        val xmlSize = hb.getLong(72) and 0x00FFFFFFFFFFFFFFL
        val xmlOffset = hb.getLong(80)
        val xmlOrigSize = hb.getLong(88)
        val xmlBytes = if (xmlSize in 1L..(16L * 1024L * 1024L)) {
            ByteArray(xmlSize.toInt()).also {
                val n = reader.readEntryRange(wimEntry, xmlOffset, it, 0, it.size)
                if (n != it.size) throw IOException("WIM XML verisi okunamadı.")
            }
        } else {
            ByteArray(0)
        }

        val bootMetaOrigOffset = hb.getLong(104)
        val bootMetaOrigSizeAndFlags = hb.getLong(96)
        val bootMetaOrigSize = hb.getLong(112)
        val bootIndex = hb.getInt(120)

        // Read full lookup / offset table
        val tableBuf = ByteArray(offsetTableSize.toInt())
        val tRead = reader.readEntryRange(wimEntry, offsetTableOffset, tableBuf, 0, tableBuf.size)
        if (tRead != tableBuf.size) {
            throw IOException("WIM kaynak tablosu tam okunamadı.")
        }

        val entryCount = (offsetTableSize / LOOKUP_ENTRY_SIZE).toInt()
        val entries = ArrayList<ResourceEntry>(entryCount)
        val tb = ByteBuffer.wrap(tableBuf).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until entryCount) {
            val off = i * LOOKUP_ENTRY_SIZE
            val sf = tb.getLong(off)
            val flags = (sf ushr 56).toInt() and 0xFF
            val compSize = sf and 0x00FFFFFFFFFFFFFFL
            val liOffset = tb.getLong(off + 8)
            val liOrigSize = tb.getLong(off + 16)
            val partNum = tb.getShort(off + 24).toInt() and 0xFFFF
            val refCount = tb.getInt(off + 26)
            val hash = ByteArray(20)
            System.arraycopy(tableBuf, off + 30, hash, 0, 20)
            val entry = ResourceEntry(
                index = i,
                flags = flags,
                compressedSize = compSize,
                origOffset = liOffset,
                originalSize = liOrigSize,
                partNumber = partNum,
                refCount = refCount,
                sha1Hash = hash
            )
            // Skip free/deleted entries if any exist in modified WIMs
            if (!entry.isFree) {
                if (entry.origOffset < WIM_HEADER_SIZE.toLong() ||
                    entry.compressedSize < 0L ||
                    entry.origOffset + entry.compressedSize > wimEntry.size
                ) {
                    throw IOException(
                        "Geçersiz WIM kaynak sınırı (#${entry.index}: offset=${entry.origOffset}, boyut=${entry.compressedSize}, toplam=${wimEntry.size})."
                    )
                }
                entries.add(entry)
            }
        }

        // Metadata resources MUST stay in Part 1
        val partResources = mutableListOf<MutableList<ResourceEntry>>()
        val partSizes = mutableListOf<Long>()

        fun ensurePart(idx: Int) {
            while (partResources.size <= idx) {
                partResources.add(mutableListOf())
                // Reserve fixed header + XML bytes for every part
                partSizes.add(WIM_HEADER_SIZE.toLong() + xmlBytes.size.toLong())
            }
        }

        ensurePart(0)
        val nonMeta = mutableListOf<ResourceEntry>()
        for (res in entries) {
            if (res.isMetadata || (bootMetaOrigOffset > 0L && res.origOffset == bootMetaOrigOffset)) {
                res.assignedPart = 1
                partResources[0].add(res)
                partSizes[0] += res.compressedSize + LOOKUP_ENTRY_SIZE.toLong()
            } else {
                nonMeta.add(res)
            }
        }

        // Sort non-metadata resources by original offset for sequential forward ISO reads
        nonMeta.sortBy { it.origOffset }

        // Pack remaining resources into Part 1, Part 2, ... keeping each file <= maxPartBytes
        var curPartIdx = 0
        for (res in nonMeta) {
            val needed = res.compressedSize + LOOKUP_ENTRY_SIZE.toLong()
            val singleLimit = maxPartBytes - WIM_HEADER_SIZE.toLong() - xmlBytes.size.toLong()
            if (needed > singleLimit) {
                throw IOException("Tek bir WIM kaynağı 3.6 GB sınırını aşıyor (${res.compressedSize} bayt). Ventoy / SAF modunu kullanın.")
            }
            if (partSizes[curPartIdx] + needed > maxPartBytes && partResources[curPartIdx].isNotEmpty()) {
                curPartIdx++
                ensurePart(curPartIdx)
            }
            val partNum = curPartIdx + 1
            res.assignedPart = partNum
            partResources[curPartIdx].add(res)
            partSizes[curPartIdx] += needed
        }

        val totalParts = partResources.size
        val plans = mutableListOf<SplitPartPlan>()

        // Build each part's resources, per-part lookup table, XML, and header (DISM/MS-WIM layout)
        for (pIdx in 0 until totalParts) {
            val partNum = pIdx + 1
            val resources = partResources[pIdx]
            var cursor = WIM_HEADER_SIZE.toLong()
            var newBootMetaOffset = 0L

            for (res in resources) {
                res.newOffset = cursor
                if (partNum == 1 && bootMetaOrigOffset > 0L && res.origOffset == bootMetaOrigOffset) {
                    newBootMetaOffset = cursor
                }
                cursor += res.compressedSize
            }

            val resTotalBytes = cursor - WIM_HEADER_SIZE.toLong()

            // Build THIS part's own lookup table containing ONLY resources residing in this part
            val partTableBuf = ByteArray(resources.size * LOOKUP_ENTRY_SIZE)
            val outTb = ByteBuffer.wrap(partTableBuf).order(ByteOrder.LITTLE_ENDIAN)
            for (i in resources.indices) {
                val res = resources[i]
                val off = i * LOOKUP_ENTRY_SIZE
                outTb.putLong(off, res.sizeAndFlags)
                outTb.putLong(off + 8, res.newOffset)
                outTb.putLong(off + 16, res.originalSize)
                outTb.putShort(off + 24, partNum.toShort())
                outTb.putInt(off + 26, res.refCount)
                System.arraycopy(res.sha1Hash, 0, partTableBuf, off + 30, 20)
            }

            // Layout matches Microsoft DISM: [Header 208B] [Resources] [Lookup Table] [XML]
            val lookupOffset = WIM_HEADER_SIZE.toLong() + resTotalBytes
            val baseLen = lookupOffset + partTableBuf.size.toLong()
            val partXmlBytes = if (partNum == 1) {
                if (xmlFlags == 0 && xmlBytes.isNotEmpty()) {
                    updatePart1XmlTotalBytes(xmlBytes, baseLen)
                } else {
                    xmlBytes
                }
            } else {
                // Resource-only continuation parts have dwImageCount = 0; emit matching minimal UTF-16LE XML
                var totalGuess = baseLen
                var candidate = ByteArray(0)
                repeat(4) {
                    candidate = "\uFEFF<WIM><TOTALBYTES>$totalGuess</TOTALBYTES></WIM>".toByteArray(Charsets.UTF_16LE)
                    val nextTotal = baseLen + candidate.size.toLong()
                    if (nextTotal == totalGuess) return@repeat
                    totalGuess = nextTotal
                }
                candidate
            }
            val xmlOffsetOut = lookupOffset + partTableBuf.size.toLong()
            val totalPartSize = xmlOffsetOut + partXmlBytes.size.toLong()

            val newHeader = headerBuf.copyOf()
            val outHb = ByteBuffer.wrap(newHeader).order(ByteOrder.LITTLE_ENDIAN)

            val newFlags = if (partNum == 1) {
                (origFlags and FLAG_HEADER_RESOURCE_ONLY.inv() and FLAG_HEADER_METADATA_ONLY.inv()) or FLAG_HEADER_SPANNED
            } else {
                (origFlags and FLAG_HEADER_METADATA_ONLY.inv()) or FLAG_HEADER_SPANNED or FLAG_HEADER_RESOURCE_ONLY
            }
            outHb.putInt(16, newFlags)
            outHb.putShort(40, partNum.toShort())
            outHb.putShort(42, totalParts.toShort())
            if (partNum > 1) {
                outHb.putInt(44, 0) // dwImageCount = 0 for resource-only continuation parts
            }

            // rhOffsetTable (for THIS part)
            if (partTableBuf.isNotEmpty()) {
                outHb.putLong(48, partTableBuf.size.toLong() and 0x00FFFFFFFFFFFFFFL)
                outHb.putLong(56, lookupOffset)
                outHb.putLong(64, partTableBuf.size.toLong())
            } else {
                for (k in 48 until 72) newHeader[k] = 0
            }

            // rhXmlData
            if (partXmlBytes.isNotEmpty()) {
                val partXmlFlags = if (partNum == 1) xmlFlags else 0
                val partXmlOrigSize = if (partNum == 1 && partXmlBytes === xmlBytes) xmlOrigSize else partXmlBytes.size.toLong()
                val xmlSf = ((partXmlFlags.toLong() and 0xFFL) shl 56) or (partXmlBytes.size.toLong() and 0x00FFFFFFFFFFFFFFL)
                outHb.putLong(72, xmlSf)
                outHb.putLong(80, xmlOffsetOut)
                outHb.putLong(88, partXmlOrigSize)
            } else {
                for (k in 72 until 96) newHeader[k] = 0
            }

            // rhBootMetadata & dwBootIndex (Part 1 only)
            if (partNum == 1 && bootMetaOrigOffset > 0L && newBootMetaOffset > 0L) {
                outHb.putLong(96, bootMetaOrigSizeAndFlags)
                outHb.putLong(104, newBootMetaOffset)
                outHb.putLong(112, bootMetaOrigSize)
                outHb.putInt(120, bootIndex)
            } else {
                for (k in 96 until 124) newHeader[k] = 0
            }

            // Zero optional integrity table to avoid stale hash mismatch
            for (k in 124 until 148) newHeader[k] = 0

            val fileName = if (partNum == 1) "$baseNameWithoutExt.swm" else "$baseNameWithoutExt$partNum.swm"

            plans.add(
                SplitPartPlan(
                    partNumber = partNum,
                    fileName = fileName,
                    totalSizeBytes = totalPartSize,
                    headerBytes = newHeader,
                    resources = resources,
                    lookupTableBytes = partTableBuf,
                    xmlBytes = partXmlBytes
                )
            )
        }

        return SplitPlan(totalParts = totalParts, parts = plans)
    }

    /**
     * Streams a single planned `.swm` part into [emit] without buffering the entire file.
     * Order strictly matches the header offsets: Header -> Resources -> Lookup Table -> XML.
     */
    fun streamPart(
        reader: UdfIsoReader,
        wimEntry: UdfIsoReader.IsoFileEntry,
        part: SplitPartPlan,
        copyBuffer: ByteArray,
        emit: (ByteArray, Int) -> Unit
    ) {
        var emitted = 0L
        emit(part.headerBytes, part.headerBytes.size)
        emitted += part.headerBytes.size

        for (res in part.resources) {
            var remaining = res.compressedSize
            var offset = res.origOffset
            while (remaining > 0L) {
                val toRead = copyBuffer.size.toLong().coerceAtMost(remaining).toInt()
                val n = reader.readEntryRange(wimEntry, offset, copyBuffer, 0, toRead)
                if (n <= 0) {
                    throw IOException("WIM kaynağı okunurken erken EOF (offset=$offset, kalan=$remaining)")
                }
                emit(copyBuffer, n)
                emitted += n
                offset += n
                remaining -= n
            }
        }

        if (part.lookupTableBytes.isNotEmpty()) {
            emit(part.lookupTableBytes, part.lookupTableBytes.size)
            emitted += part.lookupTableBytes.size
        }
        if (part.xmlBytes.isNotEmpty()) {
            emit(part.xmlBytes, part.xmlBytes.size)
            emitted += part.xmlBytes.size
        }

        if (emitted != part.totalSizeBytes) {
            throw IOException("SWM parça boyutu uyuşmazlığı: ${part.fileName} ($emitted/${part.totalSizeBytes} bayt)")
        }
    }

    /**
     * Rewrites only the root-level `<WIM><TOTALBYTES>...</TOTALBYTES>` element (before the first `<IMAGE`)
     * so Part 1 (`install.swm`) reports its own exact byte size without touching per-image sizes.
     */
    internal fun updatePart1XmlTotalBytes(xmlBytes: ByteArray, baseLen: Long): ByteArray {
        val text = String(xmlBytes, Charsets.UTF_16LE)
        val firstImageIdx = text.indexOf("<IMAGE")
        val headerSlice = if (firstImageIdx >= 0) text.substring(0, firstImageIdx) else text
        val match = Regex("<TOTALBYTES>\\d+</TOTALBYTES>").find(headerSlice) ?: return xmlBytes

        var totalGuess = baseLen + xmlBytes.size.toLong()
        var candidate = xmlBytes
        repeat(4) {
            val replaced = text.replaceRange(match.range, "<TOTALBYTES>$totalGuess</TOTALBYTES>")
            candidate = replaced.toByteArray(Charsets.UTF_16LE)
            val nextTotal = baseLen + candidate.size.toLong()
            if (nextTotal == totalGuess) return@repeat
            totalGuess = nextTotal
        }
        return candidate
    }
}
