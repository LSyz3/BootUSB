package com.example

import com.example.hardware.UsbFormatter
import com.example.iso.BootRecords
import com.example.iso.NtfsCore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NtfsCoreTest {

    private val upCase = NtfsCore.buildUpCaseTable()

    @Test
    fun bootSectorHasValidNtfs31Layout() {
        val partStart = 2048L
        val partSectors = 62_914_560L // ~30 GiB
        val vbr = NtfsCore.buildBootSector(
            partStartLba = partStart,
            partSectors = partSectors,
            sectorsPerCluster = 8, // 4096B clusters
            mftStartLcn = 4L,
            mftMirrStartLcn = 100L,
            volumeSerial = 0x1122334455667788L
        )
        assertEquals(512, vbr.size)
        assertEquals("NTFS    ", String(vbr, 3, 8, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(vbr).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(512, bb.getShort(11).toInt() and 0xFFFF)
        assertEquals(8, vbr[13].toInt() and 0xFF)
        assertEquals(0, bb.getShort(14).toInt())
        assertEquals(0xF8, vbr[21].toInt() and 0xFF)
        assertEquals(partStart.toInt(), bb.getInt(28))
        assertEquals(0x00800080, bb.getInt(36))
        assertEquals(partSectors - 1L, bb.getLong(40))
        assertEquals(4L, bb.getLong(48))
        assertEquals(100L, bb.getLong(56))
        assertEquals(0xF6, vbr[64].toInt() and 0xFF) // -10 => 1024B MFT record
        assertEquals(1, vbr[68].toInt() and 0xFF) // 4096 / 4096 = 1 cluster per INDX
        assertEquals(0x1122334455667788L, bb.getLong(72))
        assertEquals(0x55, vbr[510].toInt() and 0xFF)
        assertEquals(0xAA, vbr[511].toInt() and 0xFF)

        // Large 64 KiB clusters should encode ClustersPerIndexBuffer as -12 (0xF4) => 4096B
        val vbr64k = NtfsCore.buildBootSector(
            partStartLba = partStart,
            partSectors = partSectors,
            sectorsPerCluster = 128,
            mftStartLcn = 4L,
            mftMirrStartLcn = 100L,
            volumeSerial = 1L
        )
        assertEquals(0xF4, vbr64k[68].toInt() and 0xFF)
    }

    @Test
    fun usaFixupPreservesOriginalSectorEndWords() {
        val block = ByteArray(NtfsCore.MFT_RECORD_SIZE)
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(510, 0x1234.toShort())
        bb.putShort(1022, 0x5678.toShort())

        NtfsCore.applyUsaFixup(block, usaOffset = 48, usn = 7)

        assertEquals(48, bb.getShort(4).toInt() and 0xFFFF)
        assertEquals(3, bb.getShort(6).toInt() and 0xFFFF) // 2 sectors + USN
        assertEquals(7, bb.getShort(48).toInt() and 0xFFFF)
        assertEquals(0x1234, bb.getShort(50).toInt() and 0xFFFF)
        assertEquals(0x5678, bb.getShort(52).toInt() and 0xFFFF)
        assertEquals(7, bb.getShort(510).toInt() and 0xFFFF)
        assertEquals(7, bb.getShort(1022).toInt() and 0xFFFF)
    }

    @Test
    fun dataRunsDecodeBackToOriginalContiguousNegativeAndSparseRuns() {
        val runs = listOf(
            NtfsCore.DataRun(lcn = 4L, lengthClusters = 10L),
            NtfsCore.DataRun(lcn = 128L, lengthClusters = 128L),       // 0x80 -> must encode [80 00]
            NtfsCore.DataRun(lcn = 300L, lengthClusters = 236L),       // 0xEC (typical Win11 $MFT)
            NtfsCore.DataRun(lcn = 600L, lengthClusters = 255L),       // 0xFF
            NtfsCore.DataRun(lcn = 1000L, lengthClusters = 300L),
            NtfsCore.DataRun(lcn = 1500L, lengthClusters = 32768L),    // 0x8000 -> [00 80 00]
            NtfsCore.DataRun(lcn = 50L, lengthClusters = 5L),          // negative LCN delta
            NtfsCore.DataRun(lcn = -1L, lengthClusters = 64L),         // sparse run
            NtfsCore.DataRun(lcn = -1L, lengthClusters = 15_631_336L)  // 0xEE83E8 (64 GiB $BadClus)
        )
        val encoded = NtfsCore.encodeDataRuns(runs)
        val decoded = decodeDataRunsSigned(encoded)
        assertEquals(runs, decoded)
    }

    @Test
    fun secureIndexRootsUseMinusTwelveFor64KiBClustersAndUpCaseTieBreaksMatchNtfs3g() {
        val sec4k = NtfsCore.buildSecurePayload(clusterBytes = 4096)
        assertEquals(1, sec4k.siiIndexRoot[12].toInt() and 0xFF)
        assertEquals(1, sec4k.sdhIndexRoot[12].toInt() and 0xFF)

        val sec64k = NtfsCore.buildSecurePayload(clusterBytes = 65536)
        assertEquals(0xF4, sec64k.siiIndexRoot[12].toInt() and 0xFF)
        assertEquals(0xF4, sec64k.sdhIndexRoot[12].toInt() and 0xFF)

        // ntfs_names_full_collate CASE_SENSITIVE: "ABC" < "abc" < "BCD"
        assertTrue(NtfsCore.compareNamesUpCase("ABC", "abc", upCase) < 0)
        assertTrue(NtfsCore.compareNamesUpCase("abc", "BCD", upCase) < 0)
        assertEquals(0, NtfsCore.compareNamesUpCase("Boot", "Boot", upCase))
    }

    @Test
    fun simulatedWindows11VolumePassesStrictNtfs3gChecks() {
        val clusterBytes = 4096
        val ft = NtfsCore.currentFileTime()
        val attrDef = NtfsCore.buildAttrDefTable()
        val sec = NtfsCore.buildSecurePayload(clusterBytes)
        // Windows 11 ISO (~950 MFT records -> 238 clusters = 0xEE) on 32 GiB USB ($Bitmap = 239 clusters = 0xEF)
        val totalMftRecords = 950L
        val mftTotalBytes = totalMftRecords * NtfsCore.MFT_RECORD_SIZE
        val mftAllocatedBytes = ((mftTotalBytes + clusterBytes - 1L) / clusterBytes) * clusterBytes
        assertEquals(238L, mftAllocatedBytes / clusterBytes)
        val totalClusters = 7_815_668L
        val bitmapBytes = (totalClusters + 7L) / 8L // 976,959 B -> 239 clusters (0xEF)
        assertEquals(239L, (bitmapBytes + clusterBytes - 1L) / clusterBytes)

        val rootItems = NtfsCore.buildRootSystemDirItems(
            fileTime = ft,
            mftBytes = mftTotalBytes,
            mftMirrBytes = 4096L,
            logFileBytes = 2L * 1024L * 1024L,
            attrDefBytes = attrDef.size.toLong(),
            bitmapBytes = bitmapBytes,
            upCaseBytes = upCase.size.toLong(),
            clusterBytes = clusterBytes,
            mftAllocatedBytes = mftAllocatedBytes
        ) + listOf("boot", "efi", "sources", "support", "autorun.inf", "bootmgr", "bootmgr.efi", "setup.exe")
            .mapIndexed { idx, name ->
                NtfsCore.DirIndexItem(
                    mftRecord = NtfsCore.MFT_USER_START + idx,
                    sequenceNumber = 1,
                    parentMftRecord = NtfsCore.ROOT_MFT_RECORD,
                    parentSequenceNumber = 5,
                    name = name,
                    namespace = if (NtfsCore.isValidDos83Name(name)) NtfsCore.NS_WIN32_AND_DOS else NtfsCore.NS_WIN32,
                    fileAttrs = if (idx < 4) NtfsCore.FILE_ATTR_INDEX_VIEW else NtfsCore.FILE_ATTR_ARCHIVE,
                    dataSize = if (idx < 4) 0L else 512L * 1024L,
                    allocatedSize = if (idx < 4) 0L else 512L * 1024L,
                    fileTime = ft
                )
            }

        val rootIndex = NtfsCore.buildDirectoryIndex(rootItems, clusterBytes, upCase, rootEntryBudgetBytes = 420)
        verifyIndxAndBitmap(rootIndex)

        val mftBmp = ByteArray(((totalMftRecords + 7L) / 8L + 7L).toInt() and 7.inv())
        val sysRecords = NtfsCore.buildSystemMftRecords(
            NtfsCore.SystemVolumeLayout(
                clusterBytes = clusterBytes,
                totalVolumeClusters = totalClusters,
                mftStartLcn = 3L,
                mftTotalBytes = mftTotalBytes,
                mftAllocatedBytes = mftAllocatedBytes,
                mftBitmapBytes = mftBmp,
                mftMirrStartLcn = 2L,
                logFileStartLcn = 241L,
                logFileBytes = 2L * 1024L * 1024L,
                attrDefStartLcn = 753L,
                attrDefBytes = attrDef,
                bitmapStartLcn = 754L,
                bitmapTotalBytes = bitmapBytes,
                badClusStartLcn = 0L,
                secureStartLcn = 993L,
                securePayload = sec,
                upCaseStartLcn = 1058L,
                upCaseBytes = upCase,
                rootIndex = rootIndex,
                rootIndxStartLcn = 1090L,
                volumeLabel = "WIN11_TEST",
                fileTime = ft
            )
        )

        // Validate every single system record 0..11 with ntfs-3g's exact checks
        for (recNo in 0 until 12) {
            val raw = sysRecords.copyOfRange(recNo * NtfsCore.MFT_RECORD_SIZE, (recNo + 1) * NtfsCore.MFT_RECORD_SIZE)
            validateMftRecordLikeNtfs3g(raw, recNo.toLong(), clusterBytes)
        }
        // Verify $Secure is reachable via Root #5 $I30 lookup
        val foundNames = collectAllIndexNames(rootIndex)
        assertTrue("\$Secure must be indexed in Root #5", foundNames.contains("\$Secure"))
        assertTrue("sources must be indexed in Root #5", foundNames.contains("sources"))
        // Verify strict UpCase ordering across Root #5
        for (i in 0 until foundNames.size - 1) {
            assertTrue(
                "Root index out of order: ${foundNames[i]} vs ${foundNames[i + 1]}",
                NtfsCore.compareNamesUpCase(foundNames[i], foundNames[i + 1], upCase) < 0
            )
        }
        // Verify $Bitmap allocation aligns with Root #5 $I30 entry
        val bmpEntry = rootItems.first { it.name == "\$Bitmap" }
        assertEquals(239L * clusterBytes, bmpEntry.allocatedSize)
    }

    @Test
    fun attrDefTableHas15EntriesAndZeroTerminator() {
        val table = NtfsCore.buildAttrDefTable()
        assertEquals(16 * 160, table.size)
        val firstName = String(table, 0, "\$STANDARD_INFORMATION".length * 2, Charsets.UTF_16LE)
        assertEquals("\$STANDARD_INFORMATION", firstName)
        val bb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x10, bb.getInt(128))
        // Last entry (index 15) must be all zeroes
        val sentinel = table.copyOfRange(15 * 160, 16 * 160)
        assertTrue(sentinel.all { it == 0.toByte() })
    }

    @Test
    fun securePayloadMirrorsSdsAndMatchesHashAndIndexes() {
        val sec = NtfsCore.buildSecurePayload()
        assertEquals(NtfsCore.DEFAULT_SECURITY_ID, sec.securityId)
        assertTrue(sec.sdsBytes.size > NtfsCore.SDS_MIRROR_OFFSET)

        val bb = ByteBuffer.wrap(sec.sdsBytes).order(ByteOrder.LITTLE_ENDIAN)
        val len0 = bb.getInt(16)
        val len1 = bb.getInt(NtfsCore.SDS_MIRROR_OFFSET + 16)
        assertEquals(len0, len1)
        assertEquals(sec.securityHash, bb.getInt(0))
        assertEquals(sec.securityHash, bb.getInt(NtfsCore.SDS_MIRROR_OFFSET))
        assertEquals(sec.securityId, bb.getInt(4))
        assertEquals(sec.securityId, bb.getInt(NtfsCore.SDS_MIRROR_OFFSET + 4))
        assertEquals(0L, bb.getLong(8))
        assertEquals(NtfsCore.SDS_MIRROR_OFFSET.toLong(), bb.getLong(NtfsCore.SDS_MIRROR_OFFSET + 8))

        val sd0 = sec.sdsBytes.copyOfRange(20, len0)
        val sd1 = sec.sdsBytes.copyOfRange(NtfsCore.SDS_MIRROR_OFFSET + 20, NtfsCore.SDS_MIRROR_OFFSET + len1)
        assertArrayEquals(sd0, sd1)

        // Verify $SII and $SDH headers and keys
        val siiBb = ByteBuffer.wrap(sec.siiIndexRoot).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(NtfsCore.COLLATION_ULONG, siiBb.getInt(4))
        assertEquals(sec.securityId, siiBb.getInt(32 + 16))
        assertEquals(sec.securityHash, siiBb.getInt(32 + 20))

        val sdhBb = ByteBuffer.wrap(sec.sdhIndexRoot).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(NtfsCore.COLLATION_SECURITY_HASH, sdhBb.getInt(4))
        assertEquals(sec.securityHash, sdhBb.getInt(32 + 16))
        assertEquals(sec.securityId, sdhBb.getInt(32 + 20))
    }

    @Test
    fun systemMftRecordsAndRootDirExcludeDotAndFixUpCleanly() {
        val ft = NtfsCore.currentFileTime()
        val attrDef = NtfsCore.buildAttrDefTable()
        val sec = NtfsCore.buildSecurePayload()
        val rootItems = NtfsCore.buildRootSystemDirItems(
            fileTime = ft,
            mftBytes = 24L * 1024L,
            mftMirrBytes = 4096L,
            logFileBytes = 2L * 1024L * 1024L,
            attrDefBytes = attrDef.size.toLong(),
            bitmapBytes = 4096L,
            upCaseBytes = upCase.size.toLong()
        )
        assertEquals(11, rootItems.size)
        assertFalse(rootItems.any { it.name == "." || it.name == ".." })

        val rootIndex = NtfsCore.buildDirectoryIndex(rootItems, clusterBytes = 4096, upCase = upCase, rootEntryBudgetBytes = 420)
        assertTrue(rootIndex.indxBlocks.isNotEmpty())
        assertEquals(0, rootIndex.indxBlocks.size % NtfsCore.INDX_BLOCK_SIZE)
        verifyIndxAndBitmap(rootIndex)

        val records = NtfsCore.buildSystemMftRecords(
            NtfsCore.SystemVolumeLayout(
                clusterBytes = 4096,
                totalVolumeClusters = 100_000L,
                mftStartLcn = 4L,
                mftTotalBytes = 24L * 1024L,
                mftAllocatedBytes = 24L * 1024L,
                mftBitmapBytes = ByteArray(8) { 0xFF.toByte() },
                mftMirrStartLcn = 20L,
                logFileStartLcn = 24L,
                logFileBytes = 2L * 1024L * 1024L,
                attrDefStartLcn = 600L,
                attrDefBytes = attrDef,
                bitmapStartLcn = 610L,
                bitmapTotalBytes = 12_500L,
                badClusStartLcn = 620L,
                secureStartLcn = 630L,
                securePayload = sec,
                upCaseStartLcn = 700L,
                upCaseBytes = upCase,
                rootIndex = rootIndex,
                rootIndxStartLcn = 740L,
                volumeLabel = "WIN11_USB",
                fileTime = ft
            )
        )
        assertEquals(24 * NtfsCore.MFT_RECORD_SIZE, records.size)
        for (i in 0 until 12) {
            val base = i * NtfsCore.MFT_RECORD_SIZE
            val recBytes = records.copyOfRange(base, base + NtfsCore.MFT_RECORD_SIZE)
            assertEquals("FILE", String(recBytes, 0, 4, Charsets.US_ASCII))
            val rbb = ByteBuffer.wrap(recBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(48, rbb.getShort(4).toInt() and 0xFFFF)
            assertEquals(3, rbb.getShort(6).toInt() and 0xFFFF)
            val usn = rbb.getShort(48)
            assertEquals(usn, rbb.getShort(510))
            assertEquals(usn, rbb.getShort(1022))
            assertTrue((rbb.getShort(22).toInt() and NtfsCore.MFT_FLAG_IN_USE) != 0)
        }
        // Records 12..23 reserved/unused
        for (i in 12 until 24) {
            val base = i * NtfsCore.MFT_RECORD_SIZE
            assertEquals(0, records[base].toInt())
        }
    }

    @Test
    fun directoryIndexHandlesSmallSingleLeafAndMultiLevelBTree() {
        val ft = NtfsCore.currentFileTime()
        fun makeItems(count: Int): List<NtfsCore.DirIndexItem> = (0 until count).map { i ->
            NtfsCore.DirIndexItem(
                mftRecord = NtfsCore.MFT_USER_START + i,
                sequenceNumber = 1,
                parentMftRecord = NtfsCore.ROOT_MFT_RECORD,
                parentSequenceNumber = 5,
                name = "win_setup_component_${String.format("%04d", count - i)}.dll",
                namespace = NtfsCore.NS_WIN32,
                fileAttrs = NtfsCore.FILE_ATTR_ARCHIVE,
                dataSize = 1024L * (i + 1),
                allocatedSize = 4096L,
                fileTime = ft
            )
        }

        // Small resident directory (2 items)
        val small = NtfsCore.buildDirectoryIndex(makeItems(2), clusterBytes = 4096, upCase = upCase, rootEntryBudgetBytes = 420)
        assertEquals(0, small.indxBlocks.size)
        assertEquals(0, small.bitmapBytes.size)
        val smallCollected = collectAllIndexNames(small)
        assertEquals(2, smallCollected.size)

        // Single-leaf large directory (10 items)
        val singleLeaf = NtfsCore.buildDirectoryIndex(makeItems(10), clusterBytes = 4096, upCase = upCase, rootEntryBudgetBytes = 420)
        assertEquals(NtfsCore.INDX_BLOCK_SIZE, singleLeaf.indxBlocks.size)
        verifyIndxAndBitmap(singleLeaf)
        assertEquals(10, collectAllIndexNames(singleLeaf).size)

        // Multi-level B-tree simulating Windows `sources/` directory (1,000 items)
        val largeItems = makeItems(1000)
        val large = NtfsCore.buildDirectoryIndex(largeItems, clusterBytes = 4096, upCase = upCase, rootEntryBudgetBytes = 420)
        val blockCount = large.indxBlocks.size / NtfsCore.INDX_BLOCK_SIZE
        assertTrue("Expected multi-block INDX tree, got $blockCount blocks", blockCount > 10)
        verifyIndxAndBitmap(large)

        val collectedNames = collectAllIndexNames(large)
        assertEquals(largeItems.map { it.name }.toSet(), collectedNames.toSet())
        // Verify strict NTFS UpCase sorted order in traversal
        for (i in 0 until collectedNames.size - 1) {
            assertTrue(
                "Out of order: ${collectedNames[i]} vs ${collectedNames[i + 1]}",
                NtfsCore.compareNamesUpCase(collectedNames[i], collectedNames[i + 1], upCase) < 0
            )
        }
    }

    @Test
    fun windowsSourcesDirectoryBinaryBTreeLookupFindsEveryFile() {
        val ft = NtfsCore.currentFileTime()
        val specialNames = listOf(
            "boot.wim", "install.wim", "ei.cfg", "lang.ini", "setup.exe", "SetupHost.exe",
            "sxs", "en-us", "tr-tr", "appraiserres.dll", "arunimg.dll", "autorun.dll",
            "background_cli.bmp", "boot.sdi", "cversion.ini", "dism.exe", "dismapi.dll",
            "idwbinfo.txt", "imagex.exe", "media.dat", "mighost.exe", "pid.txt",
            "product.ini", "reagent.xml", "schema.dat", "setup.cfg", "setupprep.exe",
            "sfcn.dat", "sflcid.dat", "sflistw8.dat", "spwizeng.dll", "spwizimg.dll",
            "spwizres.dll", "udd.dll", "unattend.dll", "upgradeagent.dll", "uxlib.dll",
            "wdsclient.dll", "wimgapi.dll", "win32ui.dll", "winsetup.dll", "wpx.dll",
            "boot-fix.bin", "Win_Setup_A.dll", "win_setup_b.dll", "WIN_SETUP_C.DLL"
        )
        val generated = (0 until (1200 - specialNames.size)).map { i ->
            when (i % 5) {
                0 -> "api-ms-win-core-file-l1-${i}.dll"
                1 -> "Microsoft.Windows.Setup_${String.format("%04d", i)}.mui"
                2 -> "mig_comp-${String.format("%04d", i)}.xml"
                3 -> "pkg_${i}_x64_neutral.man"
                else -> "winpe_drv_${String.format("%04d", i)}.inf"
            }
        }
        val allNames = (specialNames + generated).distinct()
        val items = allNames.mapIndexed { idx, name ->
            NtfsCore.DirIndexItem(
                mftRecord = NtfsCore.MFT_USER_START + idx,
                sequenceNumber = 1,
                parentMftRecord = NtfsCore.MFT_USER_START,
                parentSequenceNumber = 1,
                name = name,
                namespace = if (NtfsCore.isValidDos83Name(name)) NtfsCore.NS_WIN32_AND_DOS else NtfsCore.NS_WIN32,
                fileAttrs = if (name in setOf("sxs", "en-us", "tr-tr")) NtfsCore.FILE_ATTR_INDEX_VIEW else NtfsCore.FILE_ATTR_ARCHIVE,
                dataSize = if (name == "install.wim") 5_500_000_000L else 16_384L,
                allocatedSize = if (name == "install.wim") 5_500_002_560L else 16_384L,
                fileTime = ft
            )
        }

        // Use a realistic tight root budget (280 bytes) to force deep multi-level B-tree (3+ levels)
        val built = NtfsCore.buildDirectoryIndex(items, clusterBytes = 4096, upCase = upCase, rootEntryBudgetBytes = 280)
        verifyIndxAndBitmap(built)
        val blocksCount = built.indxBlocks.size / NtfsCore.INDX_BLOCK_SIZE
        assertTrue("Expected multi-block B-tree, got $blocksCount blocks", blocksCount > 15)

        // Simulate Windows ntfs.sys binary search lookup for EVERY single filename
        for (item in items) {
            val foundRec = lookupInBTree(built, item.name)
            assertEquals("B-tree binary search failed for '${item.name}'", item.mftRecord, foundRec)
            // Also verify case-insensitive lookup (Windows WinPE opens e.g. INSTALL.WIM / BOOT.WIM)
            val foundUpper = lookupInBTree(built, item.name.uppercase())
            assertEquals("Case-insensitive B-tree lookup failed for '${item.name}'", item.mftRecord, foundUpper)
        }

        // Non-existent names must return null without looping
        assertEquals(null, lookupInBTree(built, "nonexistent_file.wim"))
        assertEquals(null, lookupInBTree(built, "000_before_first.dll"))
        assertEquals(null, lookupInBTree(built, "zzz_after_last.dll"))
    }

    private fun lookupInBTree(index: NtfsCore.BuiltDirectoryIndex, targetName: String): Long? {
        fun searchNode(buf: ByteArray, startOffset: Int, endOffset: Int, depth: Int): Long? {
            assertTrue("B-tree depth exceeded (possible cycle)", depth <= 16)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var pos = startOffset
            while (pos < endOffset) {
                val entryLen = bb.getShort(pos + 8).toInt() and 0xFFFF
                assertTrue("Invalid index entry length $entryLen at $pos", entryLen >= 16)
                val flags = bb.getInt(pos + 12)
                val hasSubNode = (flags and NtfsCore.INDEX_ENTRY_NODE) != 0
                val isEnd = (flags and NtfsCore.INDEX_ENTRY_END) != 0
                if (isEnd) {
                    if (!hasSubNode) return null
                    val childVcn = bb.getLong(pos + entryLen - 8)
                    val childBlock = index.indxBlocks.unfixupIndx(childVcn)
                    val cbb = ByteBuffer.wrap(childBlock).order(ByteOrder.LITTLE_ENDIAN)
                    return searchNode(childBlock, 24 + cbb.getInt(24), 24 + cbb.getInt(28), depth + 1)
                }
                val nameLen = buf[pos + 16 + 64].toInt() and 0xFF
                val keyName = String(buf, pos + 16 + 66, nameLen * 2, Charsets.UTF_16LE)
                val cmp = NtfsCore.compareNamesUpCase(targetName, keyName, upCase)
                // Case-insensitive match (Windows NTFS default lookup)
                if (cmp == 0 || (targetName.length == keyName.length &&
                        targetName.equals(keyName, ignoreCase = true))) {
                    return bb.getLong(pos) and 0x0000FFFFFFFFFFFFL
                }
                if (cmp < 0) {
                    if (!hasSubNode) return null
                    val childVcn = bb.getLong(pos + entryLen - 8)
                    val childBlock = index.indxBlocks.unfixupIndx(childVcn)
                    val cbb = ByteBuffer.wrap(childBlock).order(ByteOrder.LITTLE_ENDIAN)
                    return searchNode(childBlock, 24 + cbb.getInt(24), 24 + cbb.getInt(28), depth + 1)
                }
                pos += entryLen
            }
            return null
        }

        val rootBb = ByteBuffer.wrap(index.indexRootBytes).order(ByteOrder.LITTLE_ENDIAN)
        return searchNode(
            index.indexRootBytes,
            16 + rootBb.getInt(16),
            16 + rootBb.getInt(20),
            depth = 0
        )
    }

    @Test
    fun chooseNtfsClusterBytesMatchesExpectedDefaults() {
        assertEquals(4096, UsbFormatter.chooseNtfsClusterBytes(null))
        assertEquals(4096, UsbFormatter.chooseNtfsClusterBytes(4096))
        assertEquals(8192, UsbFormatter.chooseNtfsClusterBytes(8192))
        assertEquals(16384, UsbFormatter.chooseNtfsClusterBytes(16384))
        assertEquals(32768, UsbFormatter.chooseNtfsClusterBytes(32768))
        assertEquals(65536, UsbFormatter.chooseNtfsClusterBytes(65536))
        assertEquals(65536, UsbFormatter.chooseNtfsClusterBytes(131072))
    }

    @Test
    fun bootRecordsAndBuildBootAreaPreserveBpbAndRealBootCode() {
        assertEquals(440, BootRecords.MBR_WIN7_0X0.size)
        assertEquals(432, BootRecords.MBR_MSG_RUFUS_0X0.size)
        assertEquals(11, BootRecords.NTFS_BR_0X0.size)
        assertEquals(4052, BootRecords.NTFS_BR_0X54.size)
        assertEquals(11, BootRecords.FAT32_BR_0X0.size)
        assertEquals(923, BootRecords.FAT32_PE_0X52.size)
        assertEquals(528, BootRecords.FAT32_PE_0X3F0.size)
        assertEquals(512, BootRecords.FAT32_PE_0X1800.size)
        assertEquals(0x55.toByte(), BootRecords.NTFS_BR_0X54[0x1FE - 84])
        assertEquals(0xAA.toByte(), BootRecords.NTFS_BR_0X54[0x1FF - 84])

        val (vbr, bootArea) = NtfsCore.buildBootArea(
            partStartLba = 2048L,
            partSectors = 10_000_000L,
            sectorsPerCluster = 8,
            mftStartLcn = 4L,
            mftMirrStartLcn = 100L,
            volumeSerial = 0x7AFEBABE12345678L,
            clusterBytes = 4096
        )
        assertEquals(512, vbr.size)
        assertEquals(8192, bootArea.size)
        assertArrayEquals(vbr, bootArea.copyOfRange(0, 512))
        assertEquals("NTFS    ", String(bootArea, 3, 8, Charsets.US_ASCII))
        assertArrayEquals(BootRecords.NTFS_BR_0X54, bootArea.copyOfRange(84, 84 + BootRecords.NTFS_BR_0X54.size))
    }

    @Test
    fun longDirectoryNameNeverOverflows1024ByteMftRecord() {
        val longName = "VeryLongWindowsComponentDirectoryName_" + "A".repeat(170)
        val budget = 180
        assertTrue("Expected compact budget for long directory name, got $budget", budget in 120..300)

        val ft = NtfsCore.currentFileTime()
        val items = (0 until 6).map { i ->
            NtfsCore.DirIndexItem(
                mftRecord = NtfsCore.MFT_USER_START + i + 10L,
                sequenceNumber = 1,
                parentMftRecord = NtfsCore.MFT_USER_START,
                parentSequenceNumber = 1,
                name = "LongSubComponentEntry_${i}_" + "B".repeat(80),
                namespace = NtfsCore.NS_WIN32,
                fileAttrs = NtfsCore.FILE_ATTR_ARCHIVE,
                dataSize = 512L,
                allocatedSize = 4096L,
                fileTime = ft
            )
        }
        val builtIndex = NtfsCore.buildDirectoryIndex(
            items = items,
            clusterBytes = 4096,
            upCase = upCase,
            rootEntryBudgetBytes = budget
        )
        val rec = NtfsCore.MftRecordBuilder(
            recordNumber = NtfsCore.MFT_USER_START,
            sequenceNumber = 1,
            flags = NtfsCore.MFT_FLAG_IN_USE or NtfsCore.MFT_FLAG_DIRECTORY
        )
            .addResident(
                NtfsCore.ATTR_STANDARD_INFO,
                NtfsCore.encodeStandardInfo(ft, 0, NtfsCore.DEFAULT_SECURITY_ID)
            )
            .addResident(
                NtfsCore.ATTR_FILE_NAME,
                NtfsCore.encodeFileNameAttrValue(
                    parentRef = NtfsCore.fileReference(NtfsCore.ROOT_MFT_RECORD, 5),
                    name = longName,
                    namespace = NtfsCore.NS_WIN32,
                    fileAttrs = NtfsCore.FILE_ATTR_INDEX_VIEW,
                    dataSize = 0L,
                    allocatedSize = 0L,
                    fileTime = ft
                ),
                indexed = true
            )
            .addResident(
                NtfsCore.ATTR_INDEX_ROOT,
                builtIndex.indexRootBytes,
                name = "\$I30"
            )
            .addNonResident(
                NtfsCore.ATTR_INDEX_ALLOCATION,
                listOf(NtfsCore.DataRun(50L, (builtIndex.indxBlocks.size / 4096).toLong())),
                dataSize = builtIndex.indxBlocks.size.toLong(),
                allocatedSize = builtIndex.indxBlocks.size.toLong(),
                name = "\$I30"
            )
            .addResident(
                NtfsCore.ATTR_BITMAP,
                builtIndex.bitmapBytes,
                name = "\$I30"
            )
            .build()
        assertEquals(NtfsCore.MFT_RECORD_SIZE, rec.size)
        assertEquals("FILE", String(rec, 0, 4, Charsets.US_ASCII))
    }

    @Test
    fun upCaseTableKeepsWindowsIdentityMappingsAndUppercasesAscii() {
        val table = NtfsCore.buildUpCaseTable()
        assertEquals(65536 * 2, table.size)
        val bb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals(0x00DF, bb.getShort(0x00DF * 2).toInt() and 0xFFFF)
        assertEquals(0x0131, bb.getShort(0x0131 * 2).toInt() and 0xFFFF)
        assertEquals(0x017F, bb.getShort(0x017F * 2).toInt() and 0xFFFF)

        for (ch in 'a'..'z') {
            assertEquals(ch.uppercaseChar().code, bb.getShort(ch.code * 2).toInt() and 0xFFFF)
        }
        assertEquals('A'.code, bb.getShort('A'.code * 2).toInt() and 0xFFFF)
    }

    @Test
    fun fillClusterBitmapChunkMarksUsedAndTrailingBitsAllocated() {
        // Single chunk covering [0, 32): used = [0, 10), free = [10, 19), trailing = [19, 32)
        val single = ByteArray(4) { 0x55 }
        NtfsCore.fillClusterBitmapChunk(
            buf = single,
            byteOffset = 0L,
            byteLen = single.size,
            usedClustersEnd = 10L,
            totalClusters = 19L
        )
        assertEquals(0xFF, single[0].toInt() and 0xFF)
        assertEquals(0x03, single[1].toInt() and 0xFF)
        assertEquals(0xF8, single[2].toInt() and 0xFF)
        assertEquals(0xFF, single[3].toInt() and 0xFF)

        // Chunk starting inside free range and extending past totalClusters
        val tail = ByteArray(2)
        NtfsCore.fillClusterBitmapChunk(
            buf = tail,
            byteOffset = 2L,
            byteLen = tail.size,
            usedClustersEnd = 10L,
            totalClusters = 19L
        )
        assertEquals(0xF8, tail[0].toInt() and 0xFF)
        assertEquals(0xFF, tail[1].toInt() and 0xFF)

        // Purely free chunk strictly between usedClustersEnd and totalClusters
        val free = ByteArray(2) { 0xFF.toByte() }
        NtfsCore.fillClusterBitmapChunk(
            buf = free,
            byteOffset = 4L,
            byteLen = free.size,
            usedClustersEnd = 10L,
            totalClusters = 100L
        )
        assertEquals(0x00, free[0].toInt() and 0xFF)
        assertEquals(0x00, free[1].toInt() and 0xFF)
    }

    private fun verifyIndxAndBitmap(index: NtfsCore.BuiltDirectoryIndex) {
        val blockCount = index.indxBlocks.size / NtfsCore.INDX_BLOCK_SIZE
        assertEquals(0, index.indxBlocks.size % NtfsCore.INDX_BLOCK_SIZE)
        for (i in 0 until blockCount) {
            val base = i * NtfsCore.INDX_BLOCK_SIZE
            val blockBytes = index.indxBlocks.copyOfRange(base, base + NtfsCore.INDX_BLOCK_SIZE)
            assertEquals("INDX", String(blockBytes, 0, 4, Charsets.US_ASCII))
            val bb = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(i.toLong(), bb.getLong(16))
            assertEquals(40, bb.getShort(4).toInt() and 0xFFFF)
            assertEquals(9, bb.getShort(6).toInt() and 0xFFFF)
            val usn = bb.getShort(40)
            for (s in 0 until 8) {
                assertEquals(usn, bb.getShort((s + 1) * 512 - 2))
            }
            val bitSet = (index.bitmapBytes[i / 8].toInt() and (1 shl (i % 8))) != 0
            assertTrue("Bitmap bit $i must be set", bitSet)
        }
    }

    private fun collectAllIndexNames(index: NtfsCore.BuiltDirectoryIndex): List<String> {
        val names = ArrayList<String>()
        fun walkEntries(buf: ByteArray, startOffset: Int, endOffset: Int) {
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var pos = startOffset
            while (pos < endOffset) {
                val entryLen = bb.getShort(pos + 8).toInt() and 0xFFFF
                assertTrue("Invalid entry length $entryLen at $pos", entryLen >= 16)
                val flags = bb.getInt(pos + 12)
                val hasSubNode = (flags and NtfsCore.INDEX_ENTRY_NODE) != 0
                val isEnd = (flags and NtfsCore.INDEX_ENTRY_END) != 0
                if (hasSubNode) {
                    val vcn = bb.getLong(pos + entryLen - 8)
                    walkIndxBlockInternal(index.indxBlocks, vcn, names)
                }
                if (isEnd) return
                val nameLen = buf[pos + 16 + 64].toInt() and 0xFF
                val name = String(buf, pos + 16 + 66, nameLen * 2, Charsets.UTF_16LE)
                names.add(name)
                pos += entryLen
            }
        }

        val rootBb = ByteBuffer.wrap(index.indexRootBytes).order(ByteOrder.LITTLE_ENDIAN)
        val entriesRel = rootBb.getInt(16 + 0)
        val indexLen = rootBb.getInt(16 + 4)
        walkEntries(index.indexRootBytes, 16 + entriesRel, 16 + indexLen)
        return names
    }

    private fun ByteArray.unfixupIndx(vcn: Long): ByteArray {
        val base = (vcn * NtfsCore.INDX_BLOCK_SIZE).toInt()
        val copy = this.copyOfRange(base, base + NtfsCore.INDX_BLOCK_SIZE)
        val bb = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        val usaOff = bb.getShort(4).toInt() and 0xFFFF
        val usaCnt = bb.getShort(6).toInt() and 0xFFFF
        for (s in 0 until (usaCnt - 1)) {
            val orig = bb.getShort(usaOff + 2 + s * 2)
            bb.putShort((s + 1) * 512 - 2, orig)
        }
        return copy
    }

    private fun walkIndxBlockInternal(
        blocks: ByteArray,
        vcn: Long,
        out: MutableList<String>
    ) {
        val block = blocks.unfixupIndx(vcn)
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val entriesRel = bb.getInt(24 + 0)
        val indexLen = bb.getInt(24 + 4)
        var pos = 24 + entriesRel
        val endOffset = 24 + indexLen
        while (pos < endOffset) {
            val entryLen = bb.getShort(pos + 8).toInt() and 0xFFFF
            val flags = bb.getInt(pos + 12)
            val hasSubNode = (flags and NtfsCore.INDEX_ENTRY_NODE) != 0
            val isEnd = (flags and NtfsCore.INDEX_ENTRY_END) != 0
            if (hasSubNode) {
                val childVcn = bb.getLong(pos + entryLen - 8)
                walkIndxBlockInternal(blocks, childVcn, out)
            }
            if (isEnd) return
            val nameLen = block[pos + 16 + 64].toInt() and 0xFF
            val name = String(block, pos + 16 + 66, nameLen * 2, Charsets.UTF_16LE)
            out.add(name)
            pos += entryLen
        }
    }

    private fun validateMftRecordLikeNtfs3g(raw: ByteArray, expectedRecNo: Long, clusterBytes: Int) {
        assertEquals("FILE", String(raw, 0, 4, Charsets.US_ASCII))
        val rec = raw.copyOf()
        val bb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN)
        val usaOff = bb.getShort(4).toInt() and 0xFFFF
        val usaCnt = bb.getShort(6).toInt() and 0xFFFF
        assertEquals(0, usaOff % 2)
        assertTrue(usaOff >= 42)
        assertEquals(1 + rec.size / 512, usaCnt)
        val usn = bb.getShort(usaOff)
        for (s in 0 until (usaCnt - 1)) {
            assertEquals("MST fixup mismatch in rec $expectedRecNo sector $s", usn, bb.getShort((s + 1) * 512 - 2))
            bb.putShort((s + 1) * 512 - 2, bb.getShort(usaOff + 2 + s * 2))
        }
        assertEquals(rec.size, bb.getInt(28)) // bytes_allocated
        val bytesInUse = bb.getInt(24)
        assertTrue(bytesInUse in 56..rec.size)
        val attrsOff = bb.getShort(20).toInt() and 0xFFFF
        assertEquals(0, attrsOff and 7)
        assertTrue(attrsOff >= usaOff + usaCnt * 2)
        assertEquals(expectedRecNo.toInt(), bb.getInt(44))

        var off = attrsOff
        var prevType = 0x10
        while (off + 4 <= bytesInUse) {
            val type = bb.getInt(off)
            if (type == -1) return // AT_END reached cleanly
            assertTrue("Attribute type out of order in rec $expectedRecNo: 0x${type.toString(16)} < 0x${prevType.toString(16)}", type >= prevType)
            prevType = type
            val len = bb.getInt(off + 4)
            assertTrue("Bad attr len $len in rec $expectedRecNo", len >= 24 && (len and 7) == 0 && off + len <= bytesInUse)
            val nonRes = rec[off + 8].toInt() and 0xFF
            if (nonRes == 1) {
                assertTrue(len >= 64)
                val mpOff = bb.getShort(off + 32).toInt() and 0xFFFF
                assertTrue(mpOff in 64 until len)
                val lowestVcn = bb.getLong(off + 16)
                val highestVcn = bb.getLong(off + 24)
                val allocSize = bb.getLong(off + 40)
                assertTrue(highestVcn >= lowestVcn)
                val runs = decodeDataRunsSigned(rec.copyOfRange(off + mpOff, off + len))
                var vcnSum = 0L
                for (r in runs) {
                    assertTrue("Negative/zero run length decoded in rec $expectedRecNo attr 0x${type.toString(16)}: ${r.lengthClusters}", r.lengthClusters > 0L)
                    vcnSum += r.lengthClusters
                }
                if (highestVcn != 0L) {
                    assertEquals("highestVcn mismatch in rec $expectedRecNo attr 0x${type.toString(16)}", highestVcn, vcnSum - 1L)
                }
                if (lowestVcn == 0L) {
                    val expectedClusters = (allocSize + clusterBytes - 1L) / clusterBytes
                    assertEquals("cluster count mismatch in rec $expectedRecNo attr 0x${type.toString(16)}", expectedClusters, vcnSum)
                }
            }
            off += len
        }
        throw AssertionError("Missing AT_END marker in rec $expectedRecNo")
    }

    private fun decodeDataRunsSigned(bytes: ByteArray): List<NtfsCore.DataRun> {
        val out = ArrayList<NtfsCore.DataRun>()
        var pos = 0
        var prevLcn = 0L
        while (pos < bytes.size) {
            val hdr = bytes[pos++].toInt() and 0xFF
            if (hdr == 0) break
            val lenSize = hdr and 0x0F
            val offSize = (hdr ushr 4) and 0x0F
            assertTrue("Missing run length byte", lenSize > 0)
            var len = 0L
            for (i in 0 until lenSize) {
                len = len or ((bytes[pos++].toLong() and 0xFFL) shl (i * 8))
            }
            // Match ntfs-3g runlist.c:862 — run length IS sign-extended!
            val lenSignBit = 1L shl (lenSize * 8 - 1)
            if ((len and lenSignBit) != 0L) {
                len = len or (-1L shl (lenSize * 8))
            }
            assertTrue("ntfs-3g rejects negative run length: $len", len >= 0L)
            if (offSize == 0) {
                out.add(NtfsCore.DataRun(-1L, len))
            } else {
                var delta = 0L
                for (i in 0 until offSize) {
                    delta = delta or ((bytes[pos++].toLong() and 0xFFL) shl (i * 8))
                }
                val signBit = 1L shl (offSize * 8 - 1)
                if ((delta and signBit) != 0L) {
                    delta = delta or (-1L shl (offSize * 8))
                }
                prevLcn += delta
                assertTrue("ntfs-3g rejects LCN < -1: $prevLcn", prevLcn >= -1L)
                out.add(NtfsCore.DataRun(prevLcn, len))
            }
        }
        return out
    }
}
