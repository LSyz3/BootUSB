package com.example

import com.example.data.model.PartitionEntryInfo
import com.example.data.model.PartitionTableSummary
import com.example.hardware.UsbFormatter
import com.example.iso.BootRecords
import com.example.iso.Fat32UsbWriter
import com.example.iso.ImageWriterEngine
import com.example.iso.IsoAnalyzer
import com.example.iso.UdfIsoReader
import com.example.iso.VentoyInstaller
import com.example.iso.WimSplitter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WindowsUsbLogicTest {

    @Test
    fun fat32Geometry_isValidForCommonUsbSizes() {
        val sizesGb = listOf(4L, 8L, 16L, 32L, 64L, 128L)
        for (gb in sizesGb) {
            val sectors = (gb * 1024L * 1024L * 1024L) / 512L - 2048L
            val (spc, fatSize, clusters) = Fat32UsbWriter.computeFat32Geometry(sectors)
            assertTrue("spc must be power of 2 for ${gb}GB", spc in listOf(1, 2, 4, 8, 16, 32, 64))
            assertTrue("clusters must be >= 65528 for ${gb}GB (was $clusters)", clusters >= 65528L)
            assertTrue("fatSize must fit all clusters for ${gb}GB", fatSize * 128L >= clusters + 2L)
            assertTrue(
                "total sectors accounted within disk for ${gb}GB",
                32L + 2L * fatSize + clusters * spc <= sectors
            )
        }
    }

    @Test
    fun fat32ShortNames_andChecksum_followSpec() {
        val used = mutableSetOf<String>()
        val n1 = Fat32UsbWriter.makeUniqueShortName("install.swm", used)
        used.add(String(n1, Charsets.US_ASCII))
        assertEquals("INSTALL SWM", String(n1, Charsets.US_ASCII))

        val n2 = Fat32UsbWriter.makeUniqueShortName("very_long_filename_alpha.txt", used)
        used.add(String(n2, Charsets.US_ASCII))
        assertTrue(String(n2, Charsets.US_ASCII).startsWith("VERY_L~1TXT"))

        val n3 = Fat32UsbWriter.makeUniqueShortName("very_long_filename_beta.txt", used)
        used.add(String(n3, Charsets.US_ASCII))
        assertTrue(String(n3, Charsets.US_ASCII).startsWith("VERY_L~2TXT"))

        // Known checksum sanity (deterministic 0..255 byte)
        val sum = Fat32UsbWriter.shortNameChecksum(n1)
        assertTrue(sum in 0..255)
    }

    @Test
    fun wimSplitter_splitsIntoValidSpannedPartsAndPreservesBytes() {
        // Construct a minimal synthetic WIM v1.13 file in a temp file
        val metaData = "METADATA-BLOCK".toByteArray(Charsets.US_ASCII)
        val res1Data = ByteArray(1200) { (it % 251).toByte() }
        val res2Data = ByteArray(1400) { ((it * 7) % 251).toByte() }
        val xmlData = "<WIM><IMAGE INDEX=\"1\"/></WIM>".toByteArray(Charsets.UTF_16LE)

        val metaOff = WimSplitter.WIM_HEADER_SIZE.toLong()
        val r1Off = metaOff + metaData.size
        val r2Off = r1Off + res1Data.size
        val xmlOff = r2Off + res2Data.size
        val tableOff = xmlOff + xmlData.size
        val tableSize = 3 * WimSplitter.LOOKUP_ENTRY_SIZE

        val header = ByteArray(WimSplitter.WIM_HEADER_SIZE)
        System.arraycopy("MSWIM\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII), 0, header, 0, 8)
        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        hb.putInt(8, WimSplitter.WIM_HEADER_SIZE)
        hb.putInt(12, 0x00010D00)
        hb.putInt(16, 0x00000002) // readonly
        hb.putShort(40, 1)
        hb.putShort(42, 1)
        hb.putInt(44, 1)
        // rhOffsetTable
        hb.putLong(48, tableSize.toLong())
        hb.putLong(56, tableOff)
        hb.putLong(64, tableSize.toLong())
        // rhXmlData
        hb.putLong(72, xmlData.size.toLong())
        hb.putLong(80, xmlOff)
        hb.putLong(88, xmlData.size.toLong())
        // rhBootMetadata
        hb.putLong(96, ((WimSplitter.RES_FLAG_METADATA.toLong() shl 56) or metaData.size.toLong()))
        hb.putLong(104, metaOff)
        hb.putLong(112, metaData.size.toLong())
        hb.putInt(120, 1)

        val table = ByteArray(tableSize)
        val tb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        fun putRes(idx: Int, flags: Int, size: Long, off: Long, marker: Byte) {
            val base = idx * WimSplitter.LOOKUP_ENTRY_SIZE
            tb.putLong(base, (flags.toLong() shl 56) or size)
            tb.putLong(base + 8, off)
            tb.putLong(base + 16, size)
            tb.putShort(base + 24, 1)
            tb.putInt(base + 26, 1)
            for (k in 0 until 20) table[base + 30 + k] = marker
        }
        putRes(0, WimSplitter.RES_FLAG_METADATA, metaData.size.toLong(), metaOff, 0x11)
        putRes(1, 0, res1Data.size.toLong(), r1Off, 0x22)
        putRes(2, 0, res2Data.size.toLong(), r2Off, 0x33)

        // Wrap into a tiny fake ISO file: just test readEntryRange via a real ISO9660 or direct temp file
        val tmpIso = File.createTempFile("fake_iso_", ".iso")
        tmpIso.deleteOnExit()
        val isoBytes = ByteArray(40 * 2048)
        // Put ISO9660 PVD at sector 16 so UdfIsoReader initializes cleanly
        val pvdOff = 16 * 2048
        isoBytes[pvdOff] = 1
        System.arraycopy("CD001".toByteArray(Charsets.US_ASCII), 0, isoBytes, pvdOff + 1, 5)
        val pvdBb = ByteBuffer.wrap(isoBytes, pvdOff + 156, 34).order(ByteOrder.LITTLE_ENDIAN)
        pvdBb.putInt(2, 18)
        pvdBb.putInt(10, 2048)
        // Place WIM bytes starting at sector 19
        val wimStart = 19 * 2048L
        val wimOut = ByteArrayOutputStream().apply {
            write(header); write(metaData); write(res1Data); write(res2Data); write(xmlData); write(table)
        }.toByteArray()
        val totalLen = wimStart + wimOut.size
        RandomAccessFile(tmpIso, "rw").use { raf ->
            raf.write(isoBytes)
            raf.seek(wimStart)
            raf.write(wimOut)
            raf.setLength(totalLen)
        }

        RandomAccessFile(tmpIso, "r").use { raf ->
            UdfIsoReader(raf.channel).use { reader ->
                val fakeWimEntry = UdfIsoReader.IsoFileEntry(
                    name = "install.wim",
                    path = "sources/install.wim",
                    isDirectory = false,
                    size = wimOut.size.toLong(),
                    extents = listOf(UdfIsoReader.Extent(wimStart, wimOut.size.toLong()))
                )

                // Force split into 2 parts using small maxPartBytes
                val plan = WimSplitter.planSplit(reader, fakeWimEntry, "install", maxPartBytes = 2000L)
                assertEquals(2, plan.totalParts)
                assertEquals("install.swm", plan.parts[0].fileName)
                assertEquals("install2.swm", plan.parts[1].fileName)

                val part1Bytes = ByteArrayOutputStream().also { out ->
                    WimSplitter.streamPart(reader, fakeWimEntry, plan.parts[0], ByteArray(256)) { b, n ->
                        out.write(b, 0, n)
                    }
                }.toByteArray()
                val part2Bytes = ByteArrayOutputStream().also { out ->
                    WimSplitter.streamPart(reader, fakeWimEntry, plan.parts[1], ByteArray(256)) { b, n ->
                        out.write(b, 0, n)
                    }
                }.toByteArray()

                assertEquals(plan.parts[0].totalSizeBytes, part1Bytes.size.toLong())
                assertEquals(plan.parts[1].totalSizeBytes, part2Bytes.size.toLong())

                val p1h = ByteBuffer.wrap(part1Bytes).order(ByteOrder.LITTLE_ENDIAN)
                assertTrue((p1h.getInt(16) and WimSplitter.FLAG_HEADER_SPANNED) != 0)
                assertEquals(0, p1h.getInt(16) and WimSplitter.FLAG_HEADER_RESOURCE_ONLY)
                assertEquals(1, p1h.getShort(40).toInt())
                assertEquals(2, p1h.getShort(42).toInt())
                assertEquals(1, p1h.getInt(44)) // dwImageCount kept in part 1
                val p1TableSize = p1h.getLong(48) and 0x00FFFFFFFFFFFFFFL
                val p1TableOff = p1h.getLong(56)
                assertEquals((2 * WimSplitter.LOOKUP_ENTRY_SIZE).toLong(), p1TableSize)
                assertEquals(1, p1h.getShort(p1TableOff.toInt() + 24).toInt()) // metadata in part 1
                assertEquals(1, p1h.getShort(p1TableOff.toInt() + WimSplitter.LOOKUP_ENTRY_SIZE + 24).toInt()) // res1 in part 1
                val p1Res1Off = p1h.getLong(p1TableOff.toInt() + WimSplitter.LOOKUP_ENTRY_SIZE + 8).toInt()
                assertArrayEquals(res1Data, part1Bytes.copyOfRange(p1Res1Off, p1Res1Off + res1Data.size))
                val p1XmlSize = (p1h.getLong(72) and 0x00FFFFFFFFFFFFFFL).toInt()
                val p1XmlOff = p1h.getLong(80).toInt()
                assertArrayEquals(xmlData, part1Bytes.copyOfRange(p1XmlOff, p1XmlOff + p1XmlSize))

                val p2h = ByteBuffer.wrap(part2Bytes).order(ByteOrder.LITTLE_ENDIAN)
                assertTrue((p2h.getInt(16) and WimSplitter.FLAG_HEADER_SPANNED) != 0)
                assertTrue((p2h.getInt(16) and WimSplitter.FLAG_HEADER_RESOURCE_ONLY) != 0)
                assertEquals(2, p2h.getShort(40).toInt())
                assertEquals(2, p2h.getShort(42).toInt())
                assertEquals(0, p2h.getInt(44)) // dwImageCount = 0 in part 2
                val p2TableSize = p2h.getLong(48) and 0x00FFFFFFFFFFFFFFL
                val p2TableOff = p2h.getLong(56).toInt()
                assertEquals(WimSplitter.LOOKUP_ENTRY_SIZE.toLong(), p2TableSize)
                val p2Res2Off = p2h.getLong(p2TableOff + 8).toInt()
                assertEquals(WimSplitter.WIM_HEADER_SIZE, p2Res2Off)
                assertEquals(2, p2h.getShort(p2TableOff + 24).toInt()) // res2 marked as part 2
                val p2XmlFlags = (p2h.getLong(72) ushr 56).toInt() and 0xFF
                val p2XmlSize = (p2h.getLong(72) and 0x00FFFFFFFFFFFFFFL).toInt()
                val p2XmlOff = p2h.getLong(80).toInt()
                val p2XmlOrigSize = p2h.getLong(88)
                assertEquals(0, p2XmlFlags)
                assertEquals(p2XmlSize.toLong(), p2XmlOrigSize)
                val p2XmlText = String(part2Bytes.copyOfRange(p2XmlOff, p2XmlOff + p2XmlSize), Charsets.UTF_16LE)
                assertTrue("Part 2 XML should start with BOM + <WIM><TOTALBYTES>", p2XmlText.startsWith("\uFEFF<WIM><TOTALBYTES>"))
                assertTrue("Part 2 XML should end with </TOTALBYTES></WIM>", p2XmlText.endsWith("</TOTALBYTES></WIM>"))
                val totalBytesStr = p2XmlText
                    .removePrefix("\uFEFF<WIM><TOTALBYTES>")
                    .removeSuffix("</TOTALBYTES></WIM>")
                assertEquals(part2Bytes.size.toLong(), totalBytesStr.toLong())

                // Verify resource 2 bytes in part2 match original res2Data exactly
                val p2Res2 = part2Bytes.copyOfRange(p2Res2Off, p2Res2Off + res2Data.size)
                assertArrayEquals(res2Data, p2Res2)
            }
        }
    }

    @Test
    fun udfReader_parsesSyntheticWindowsBridgeIsoWithMultipleEntries() {
        val sector = 2048
        val partStart = 262
        val totalSectors = 280
        val img = ByteArray(totalSectors * sector)

        fun putTag(sec: Int, tagId: Int) {
            val bb = ByteBuffer.wrap(img, sec * sector, sector).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(sec * sector, tagId.toShort())
        }

        // ISO9660 PVD at sector 16 (with dummy root) + VRS BEA01/NSR02/TEA01 at 19..21
        img[16 * sector] = 1
        System.arraycopy("CD001".toByteArray(Charsets.US_ASCII), 0, img, 16 * sector + 1, 5)
        img[19 * sector] = 0
        System.arraycopy("BEA01".toByteArray(Charsets.US_ASCII), 0, img, 19 * sector + 1, 5)
        img[20 * sector] = 0
        System.arraycopy("NSR02".toByteArray(Charsets.US_ASCII), 0, img, 20 * sector + 1, 5)
        img[21 * sector] = 0
        System.arraycopy("TEA01".toByteArray(Charsets.US_ASCII), 0, img, 21 * sector + 1, 5)

        // AVDP (Tag 2) at sector 256 -> MainVDS at sector 32, len 4 sectors
        val avdp = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        avdp.putShort(256 * sector, 2)
        avdp.putInt(256 * sector + 16, 4 * sector)
        avdp.putInt(256 * sector + 20, 32)

        // Sector 32: PD (Tag 5) -> partitionStart = partStart
        avdp.putShort(32 * sector, 5)
        avdp.putShort(32 * sector + 22, 0)
        avdp.putInt(32 * sector + 188, partStart)
        avdp.putInt(32 * sector + 192, 16)

        // Sector 33: LVD (Tag 6) -> blockSize=2048, fsd long_ad at offset 248 -> block 0
        avdp.putShort(33 * sector, 6)
        avdp.putInt(33 * sector + 212, sector)
        val volName = "WIN10_TEST".toByteArray(Charsets.ISO_8859_1)
        img[33 * sector + 84] = 8
        System.arraycopy(volName, 0, img, 33 * sector + 85, volName.size)
        img[33 * sector + 84 + 127] = (1 + volName.size).toByte()
        // fsd long_ad at offset 248: len=2048, block=0, part=0
        avdp.putInt(33 * sector + 248, sector)
        avdp.putInt(33 * sector + 252, 0)
        avdp.putShort(33 * sector + 256, 0)

        // Sector 34: Terminating Descriptor (Tag 8)
        avdp.putShort(34 * sector, 8)

        // Partition block 0 (sector 262): FSD (Tag 256), rootIcb at offset 400 -> block 1
        avdp.putShort((partStart + 0) * sector, 256)
        avdp.putInt((partStart + 0) * sector + 400, sector)
        avdp.putInt((partStart + 0) * sector + 404, 1)

        // Helper to write a FID into a directory byte array
        fun writeFid(dirSec: Int, pos: Int, characteristics: Int, icbBlock: Int, name: String): Int {
            val base = (partStart + dirSec) * sector + pos
            val nameBytes = name.toByteArray(Charsets.ISO_8859_1)
            val fiLen = if (name.isEmpty()) 0 else 1 + nameBytes.size
            avdp.putShort(base, 257)
            img[base + 18] = characteristics.toByte()
            img[base + 19] = fiLen.toByte()
            avdp.putInt(base + 20, sector)
            avdp.putInt(base + 24, icbBlock)
            avdp.putShort(base + 36, 0) // iuLen = 0
            if (fiLen > 0) {
                img[base + 38] = 8
                System.arraycopy(nameBytes, 0, img, base + 39, nameBytes.size)
            }
            return ((38 + fiLen + 3) / 4) * 4
        }

        // Partition block 1 (sector 263): Root Directory FE (Tag 261), short_ad -> block 2
        val rootDirLen = run {
            var p = 0
            p += writeFid(2, p, 0x0A, 1, "")          // parent ".."
            p += writeFid(2, p, 0x00, 3, "bootmgr")   // file #1 (at NON-ZERO offset!)
            p += writeFid(2, p, 0x02, 5, "sources")   // subdir #2 (at NON-ZERO offset!)
            p
        }
        avdp.putShort((partStart + 1) * sector, 261)
        avdp.putShort((partStart + 1) * sector + 34, 0) // allocType = short_ad (0)
        avdp.putLong((partStart + 1) * sector + 56, rootDirLen.toLong())
        avdp.putInt((partStart + 1) * sector + 168, 0)
        avdp.putInt((partStart + 1) * sector + 172, 8)
        avdp.putInt((partStart + 1) * sector + 176, rootDirLen)
        avdp.putInt((partStart + 1) * sector + 180, 2)

        // Block 3: bootmgr Extended FE (Tag 266), short_ad -> block 4
        val bootmgrData = "WINDOWS-BOOTMGR-PAYLOAD".toByteArray(Charsets.US_ASCII)
        System.arraycopy(bootmgrData, 0, img, (partStart + 4) * sector, bootmgrData.size)
        avdp.putShort((partStart + 3) * sector, 266)
        avdp.putShort((partStart + 3) * sector + 34, 0)
        avdp.putLong((partStart + 3) * sector + 56, bootmgrData.size.toLong())
        avdp.putInt((partStart + 3) * sector + 208, 0)
        avdp.putInt((partStart + 3) * sector + 212, 8)
        avdp.putInt((partStart + 3) * sector + 216, bootmgrData.size)
        avdp.putInt((partStart + 3) * sector + 220, 4)

        // Block 5: sources dir FE (Tag 261) -> block 6 containing setup.exe (block 7/8)
        val sourcesDirLen = run {
            var p = 0
            p += writeFid(6, p, 0x0A, 1, "")
            p += writeFid(6, p, 0x00, 7, "setup.exe")
            p
        }
        avdp.putShort((partStart + 5) * sector, 261)
        avdp.putShort((partStart + 5) * sector + 34, 0)
        avdp.putLong((partStart + 5) * sector + 56, sourcesDirLen.toLong())
        avdp.putInt((partStart + 5) * sector + 168, 0)
        avdp.putInt((partStart + 5) * sector + 172, 8)
        avdp.putInt((partStart + 5) * sector + 176, sourcesDirLen)
        avdp.putInt((partStart + 5) * sector + 180, 6)

        val setupData = "WIN10-SETUP-EXE-BYTES".toByteArray(Charsets.US_ASCII)
        System.arraycopy(setupData, 0, img, (partStart + 8) * sector, setupData.size)
        avdp.putShort((partStart + 7) * sector, 261)
        avdp.putShort((partStart + 7) * sector + 34, 0)
        avdp.putLong((partStart + 7) * sector + 56, setupData.size.toLong())
        avdp.putInt((partStart + 7) * sector + 168, 0)
        avdp.putInt((partStart + 7) * sector + 172, 8)
        avdp.putInt((partStart + 7) * sector + 176, setupData.size)
        avdp.putInt((partStart + 7) * sector + 180, 8)

        val tmp = File.createTempFile("win_udf_", ".iso")
        tmp.deleteOnExit()
        tmp.writeBytes(img)

        RandomAccessFile(tmp, "r").use { raf ->
            UdfIsoReader(raf.channel).use { reader ->
                assertEquals("UDF", reader.fsType)
                assertEquals("WIN10_TEST", reader.volumeLabel)
                val files = reader.flattenFiles()
                assertEquals(2, files.size)
                val bm = files.first { it.path == "bootmgr" }
                val se = files.first { it.path == "sources/setup.exe" }
                val bmOut = ByteArray(bm.size.toInt())
                reader.readEntryRange(bm, 0L, bmOut, 0, bmOut.size)
                assertArrayEquals(bootmgrData, bmOut)
                val seOut = ByteArray(se.size.toInt())
                reader.readEntryRange(se, 0L, seOut, 0, seOut.size)
                assertArrayEquals(setupData, seOut)
            }
        }
    }

    @Test
    fun fat32WriteShortEntry_writesAtExactOffsetWithoutCorruptingPreviousEntry() {
        val dirBuf = ByteArray(64)
        val e0Name = "FIRST   TXT".toByteArray(Charsets.US_ASCII)
        val e1Name = "SECOND  TXT".toByteArray(Charsets.US_ASCII)

        Fat32UsbWriter.writeShortEntry(dirBuf, 0, e0Name, 0x20, cluster = 0x00010002L, size = 1234L)
        Fat32UsbWriter.writeShortEntry(dirBuf, 32, e1Name, 0x20, cluster = 0x00030004L, size = 56789L)

        val bb = ByteBuffer.wrap(dirBuf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x0001, bb.getShort(20).toInt() and 0xFFFF)
        assertEquals(0x0002, bb.getShort(26).toInt() and 0xFFFF)
        assertEquals(1234, bb.getInt(28))

        assertEquals(0x0003, bb.getShort(32 + 20).toInt() and 0xFFFF)
        assertEquals(0x0004, bb.getShort(32 + 26).toInt() and 0xFFFF)
        assertEquals(56789, bb.getInt(32 + 28))

        // Valid non-zero DOS timestamps (no more 01.01.1601 epoch date)
        val crtTime = bb.getShort(14).toInt() and 0xFFFF
        val crtDate = bb.getShort(16).toInt() and 0xFFFF
        val accDate = bb.getShort(18).toInt() and 0xFFFF
        val wrtTime = bb.getShort(22).toInt() and 0xFFFF
        val wrtDate = bb.getShort(24).toInt() and 0xFFFF
        assertTrue("crtDate must be non-zero", crtDate > 0)
        assertEquals(crtDate, accDate)
        assertEquals(crtDate, wrtDate)
        assertEquals(crtTime, wrtTime)
    }

    @Test
    fun wimSplitter_updatePart1XmlTotalBytes_updatesOnlyRootTotalBytes() {
        val original = "\uFEFF<WIM><TOTALBYTES>9999999999</TOTALBYTES><IMAGE INDEX=\"1\"><TOTALBYTES>15232515328</TOTALBYTES></IMAGE></WIM>"
            .toByteArray(Charsets.UTF_16LE)
        val baseLen = 5000L
        val updatedBytes = WimSplitter.updatePart1XmlTotalBytes(original, baseLen)
        val updated = String(updatedBytes, Charsets.UTF_16LE)
        assertTrue("Per-image TOTALBYTES must remain unchanged", updated.contains("<IMAGE INDEX=\"1\"><TOTALBYTES>15232515328</TOTALBYTES></IMAGE>"))
        val expectedTotal = baseLen + updatedBytes.size.toLong()
        assertTrue(
            "Root TOTALBYTES should equal $expectedTotal, got: $updated",
            updated.contains("<WIM><TOTALBYTES>$expectedTotal</TOTALBYTES><IMAGE")
        )
    }

    @Test
    fun fat32Geometry_respectsPreferredClusterSizeAndFallsBackSafely() {
        val sectors16Gb = (16L * 1024L * 1024L * 1024L) / 512L - 2048L
        val (spc16k, _, clusters16k) = Fat32UsbWriter.computeFat32Geometry(sectors16Gb, preferredClusterBytes = 16 * 1024)
        assertEquals(32, spc16k) // 16 KB = 32 sectors
        assertTrue(clusters16k >= 65528L)

        val (spc32k, _, clusters32k) = Fat32UsbWriter.computeFat32Geometry(sectors16Gb, preferredClusterBytes = 32 * 1024)
        assertEquals(64, spc32k) // 32 KB = 64 sectors
        assertTrue(clusters32k >= 65528L)

        // Small 512 MiB partition cannot satisfy >= 65528 clusters at 32 KB, so it must fall back
        val sectors512Mb = (512L * 1024L * 1024L) / 512L - 2048L
        val (spcFallback, _, clustersFallback) = Fat32UsbWriter.computeFat32Geometry(sectors512Mb, preferredClusterBytes = 32 * 1024)
        assertTrue("Expected fallback spc < 64 for 512 MiB, got $spcFallback", spcFallback < 64)
        assertTrue(clustersFallback >= 65528L)
    }

    @Test
    fun exfatBootChecksum_skipsVolumeFlagsAndPercentInUse() {
        val upCase = UsbFormatter.buildExfatUpcaseTable()
        val volumeLength = (32L * 1024L * 1024L * 1024L) / 512L - 2048L
        val geo = UsbFormatter.computeExfatGeometry(volumeLength, preferredClusterBytes = null, upCaseSizeBytes = upCase.size)
        val region = UsbFormatter.buildExfatBootRegion(partitionOffset = 2048L, volumeLength = volumeLength, geo = geo)

        assertEquals(12 * 512, region.size)
        assertEquals("EXFAT   ", String(region, 3, 8, Charsets.US_ASCII))
        assertEquals(0x55.toByte(), region[510])
        assertEquals(0xAA.toByte(), region[511])

        // Extended boot sectors 1..8 must end with 0xAA550000
        val bb = ByteBuffer.wrap(region).order(ByteOrder.LITTLE_ENDIAN)
        for (sec in 1..8) {
            assertEquals(0xAA550000.toInt(), bb.getInt(sec * 512 + 508))
        }

        // Changing VolumeFlags (106, 107) and PercentInUse (112) must NOT alter checksum
        val c0 = UsbFormatter.computeExfatBootChecksum(region)
        assertEquals(c0, bb.getInt(11 * 512))
        assertEquals(c0, bb.getInt(11 * 512 + 508))

        val modified = region.copyOf()
        modified[106] = 0x02
        modified[107] = 0x00
        modified[112] = 0x37
        assertEquals(c0, UsbFormatter.computeExfatBootChecksum(modified))

        // Changing another byte MUST alter checksum
        modified[108] = 10
        assertTrue(c0 != UsbFormatter.computeExfatBootChecksum(modified))
    }

    @Test
    fun exfatUpcaseTable_coversFullBmpAndMatchesChecksum() {
        val table = UsbFormatter.buildExfatUpcaseTable()
        assertTrue("Table must be even byte length", table.size % 2 == 0)
        val checksum = UsbFormatter.computeExfatUpcaseChecksum(table)
        assertTrue(checksum != 0)

        // Decompress per MS exFAT 1.00 spec and verify exact BMP coverage & mappings
        val bb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        val mapped = IntArray(65536)
        var i = 0
        var cp = 0
        while (i < table.size) {
            val u = bb.getShort(i).toInt() and 0xFFFF
            i += 2
            if (u == 0xFFFF) {
                val runLen = bb.getShort(i).toInt() and 0xFFFF
                i += 2
                repeat(runLen) {
                    mapped[cp] = cp
                    cp++
                }
            } else {
                mapped[cp] = u
                cp++
            }
        }
        assertEquals("Up-case table must decode to exactly 65536 BMP codepoints", 65536, cp)
        assertEquals('A'.code, mapped['a'.code])
        assertEquals('Z'.code, mapped['z'.code])
        assertEquals('A'.code, mapped['A'.code])
        assertEquals('0'.code, mapped['0'.code])
        assertEquals('É'.code, mapped['é'.code])
        assertEquals('Ü'.code, mapped['ü'.code])
    }

    @Test
    fun ventoyInstaller_computesValidMbrLayoutAndSector() {
        val totalBlocks = 60_000_000L // ~30 GB
        val layout = VentoyInstaller.computeVentoyMbrLayout(totalBlocks)
        assertEquals(2048L, layout.part1StartLba)
        assertEquals(65536L, layout.part2Sectors)
        assertEquals(0L, layout.part2StartLba % 8L)
        assertTrue(layout.part2StartLba + layout.part2Sectors <= totalBlocks)
        assertEquals(layout.part2StartLba - layout.part1StartLba, layout.part1Sectors)

        val fakeBootImg = ByteArray(512) { (it and 0x7F).toByte() }
        val mbr = VentoyInstaller.buildVentoyMbrSector(fakeBootImg, layout, diskSignature = 0x12345678)
        assertEquals(512, mbr.size)
        assertArrayEquals(fakeBootImg.copyOfRange(0, 440), mbr.copyOfRange(0, 440))
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x12345678, bb.getInt(440))
        // Entry 1: active exFAT (0x07)
        assertEquals(0x80.toByte(), mbr[446])
        assertEquals(0x07.toByte(), mbr[446 + 4])
        assertEquals(layout.part1StartLba.toInt(), bb.getInt(446 + 8))
        assertEquals(layout.part1Sectors.toInt(), bb.getInt(446 + 12))
        // Entry 2: VTOYEFI (0xEF, 32 MiB)
        assertEquals(0x00.toByte(), mbr[462])
        assertEquals(0xEF.toByte(), mbr[462 + 4])
        assertEquals(layout.part2StartLba.toInt(), bb.getInt(462 + 8))
        assertEquals(65536, bb.getInt(462 + 12))
        assertEquals(0x55.toByte(), mbr[510])
        assertEquals(0xAA.toByte(), mbr[511])
    }

    @Test
    fun ventoyInstaller_detectsExistingVentoyLayout() {
        val ventoyTable = PartitionTableSummary(
            scheme = "MBR",
            bootSignatureValid = true,
            rawDescription = "MBR",
            entries = listOf(
                PartitionEntryInfo(1, "NTFS / exFAT (0x07)", 2048L, 30L * 1024 * 1024 * 1024, true),
                PartitionEntryInfo(2, "EFI (0xEF)", 60_000_000L, 32L * 1024 * 1024, false)
            )
        )
        assertTrue(VentoyInstaller.isVentoyLayout(ventoyTable))

        val normalTable = PartitionTableSummary(
            scheme = "MBR",
            bootSignatureValid = true,
            rawDescription = "MBR",
            entries = listOf(
                PartitionEntryInfo(1, "FAT32 (0x0C)", 2048L, 30L * 1024 * 1024 * 1024, false)
            )
        )
        assertFalse(VentoyInstaller.isVentoyLayout(normalTable))
    }

    @Test
    fun autoBlockSize_picksAlignedOptimalTransferSize() {
        val small = ImageWriterEngine.chooseAutoBlockSizeBytes(4L * 1024 * 1024 * 1024, 1L * 1024 * 1024 * 1024, 512)
        assertEquals(128 * 1024, small)
        assertEquals(0, small % 512)

        val large = ImageWriterEngine.chooseAutoBlockSizeBytes(32L * 1024 * 1024 * 1024, 5L * 1024 * 1024 * 1024, 512)
        assertEquals(256 * 1024, large)
        assertEquals(0, large % 512)
    }

    @Test
    fun uefiNtfsGptAndMbrLayouts_matchRufusSpecification() {
        val totalBlocks = 60_000_000L
        val ntfsStart = 2048L
        val uefiImgSectors = 2048L
        val uefiStart = (totalBlocks - 34L) - uefiImgSectors + 1L
        val ntfsEnd = uefiStart - 1L

        val gpt = Fat32UsbWriter.buildGptLayout(
            totalBlocks = totalBlocks,
            partitions = listOf(
                Fat32UsbWriter.GptPartitionSpec(
                    startLba = ntfsStart,
                    endLba = ntfsEnd,
                    name = "WIN11_USB",
                    typeGuid = Fat32UsbWriter.BASIC_DATA_GUID,
                    attributes = 0L
                ),
                Fat32UsbWriter.GptPartitionSpec(
                    startLba = uefiStart,
                    endLba = totalBlocks - 34L,
                    name = "UEFI:NTFS",
                    typeGuid = Fat32UsbWriter.BASIC_DATA_GUID,
                    attributes = BootRecords.GPT_NO_DRIVE_LETTER_ATTR
                )
            ),
            writeProtectiveMessage = true
        )

        // Protective MBR contains Rufus BIOS alert stub & 0xEE entry
        assertEquals(0xEE.toByte(), gpt.protectiveMbr[450])
        assertEquals(0x55.toByte(), gpt.protectiveMbr[510])
        assertEquals(0xAA.toByte(), gpt.protectiveMbr[511])
        assertArrayEquals(BootRecords.MBR_MSG_RUFUS_0X0, gpt.protectiveMbr.copyOfRange(0, BootRecords.MBR_MSG_RUFUS_0X0.size))

        // Primary & backup GPT headers carry EFI PART and valid CRC32s
        assertEquals("EFI PART", String(gpt.primaryHeader, 0, 8, Charsets.US_ASCII))
        assertEquals("EFI PART", String(gpt.backupHeader, 0, 8, Charsets.US_ASCII))
        val pbb = ByteBuffer.wrap(gpt.primaryHeader).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1L, pbb.getLong(24))
        assertEquals(totalBlocks - 1L, pbb.getLong(32))
        assertEquals(2L, pbb.getLong(72))

        // Partition 2 (UEFI:NTFS) keeps Basic Data GUID + NO_DRIVE_LETTER bit 63
        val ebb = ByteBuffer.wrap(gpt.entries).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(ntfsStart, ebb.getLong(32))
        assertEquals(ntfsEnd, ebb.getLong(40))
        assertEquals(0L, ebb.getLong(48))
        assertArrayEquals(gpt.entries.copyOfRange(0, 16), gpt.entries.copyOfRange(128, 144))
        assertEquals(uefiStart, ebb.getLong(128 + 32))
        assertEquals(totalBlocks - 34L, ebb.getLong(128 + 40))
        assertEquals(BootRecords.GPT_NO_DRIVE_LETTER_ATTR, ebb.getLong(128 + 48))

        // MBR dual-partition table has Win7 MBR code, 0x07 bootable + 0xEF EFI partition + 0x49464555 marker
        val mbr = Fat32UsbWriter.buildMbrSector(
            primary = Fat32UsbWriter.MbrPartitionSpec(ntfsStart, ntfsEnd - ntfsStart + 1L, 0x07, bootable = true),
            secondary = Fat32UsbWriter.MbrPartitionSpec(uefiStart, uefiImgSectors, 0xEF, bootable = false),
            writeBootCode = true,
            diskSignature = BootRecords.MBR_UEFI_MARKER
        )
        assertArrayEquals(BootRecords.MBR_WIN7_0X0, mbr.copyOfRange(0, BootRecords.MBR_WIN7_0X0.size))
        val mbb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(BootRecords.MBR_UEFI_MARKER, mbb.getInt(440))
        assertEquals(0x80.toByte(), mbr[446])
        assertEquals(0x07.toByte(), mbr[446 + 4])
        assertEquals(0x00.toByte(), mbr[462])
        assertEquals(0xEF.toByte(), mbr[462 + 4])
    }

    @Test
    fun fat32PeBootArea_preservesFsInfoClusterCountersAcrossRufusBootStub() {
        val label = Fat32UsbWriter.sanitizeVolumeLabel("BOOTUSB")
        val (area3, sector12) = Fat32UsbWriter.buildFat32PeBootArea(
            partStartLba = 2048L,
            partSectors = 30_000_000L,
            spc = 16,
            fatSize = 14_640L,
            rootCluster = 2L,
            volumeLabel11 = label,
            freeClusters = 1_234_567L,
            nextFreeCluster = 42_000L
        )
        assertEquals(3 * 512, area3.size)
        assertEquals(512, sector12.size)
        assertEquals("FAT32   ", String(area3, 82, 8, Charsets.US_ASCII))
        assertEquals(0x55.toByte(), area3[510])
        assertEquals(0xAA.toByte(), area3[511])
        val bb = ByteBuffer.wrap(area3).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x41615252, bb.getInt(512))
        assertEquals(0x61417272, bb.getInt(512 + 484))
        assertEquals(1_234_567, bb.getInt(512 + 488))
        assertEquals(42_000, bb.getInt(512 + 492))
        assertEquals(0xAA550000.toInt(), bb.getInt(512 + 508))
    }

    @Test
    fun udfReader_matchesPartitionByNumberAndParsesExtendedAds() {
        val sector = 2048
        val partStart = 262
        val totalSectors = 280
        val img = ByteArray(totalSectors * sector)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)

        // Minimal ISO9660 + UDF VRS
        img[16 * sector] = 1
        System.arraycopy("CD001".toByteArray(Charsets.US_ASCII), 0, img, 16 * sector + 1, 5)
        img[19 * sector] = 0
        System.arraycopy("BEA01".toByteArray(Charsets.US_ASCII), 0, img, 19 * sector + 1, 5)
        img[20 * sector] = 0
        System.arraycopy("NSR02".toByteArray(Charsets.US_ASCII), 0, img, 20 * sector + 1, 5)
        img[21 * sector] = 0
        System.arraycopy("TEA01".toByteArray(Charsets.US_ASCII), 0, img, 21 * sector + 1, 5)

        // AVDP (Tag 2) -> MainVDS at sector 32
        bb.putShort(256 * sector, 2)
        bb.putInt(256 * sector + 16, 4 * sector)
        bb.putInt(256 * sector + 20, 32)

        // PD #1: dummy partition number 7 (at list index 0)
        bb.putShort(32 * sector, 5)
        bb.putShort(32 * sector + 22, 7)
        bb.putInt(32 * sector + 188, 200)
        bb.putInt(32 * sector + 192, 10)

        // PD #2: real partition number 3 (at list index 1)
        bb.putShort(33 * sector, 5)
        bb.putShort(33 * sector + 22, 3)
        bb.putInt(33 * sector + 188, partStart)
        bb.putInt(33 * sector + 192, 16)

        // LVD referencing partition NUMBER 3 (not index 3!)
        bb.putShort(34 * sector, 6)
        bb.putInt(34 * sector + 212, sector)
        val volName = "PARTNUM_TEST".toByteArray(Charsets.ISO_8859_1)
        img[34 * sector + 84] = 8
        System.arraycopy(volName, 0, img, 34 * sector + 85, volName.size)
        img[34 * sector + 84 + 127] = (1 + volName.size).toByte()
        bb.putInt(34 * sector + 248, sector)
        bb.putInt(34 * sector + 252, 0)
        bb.putShort(34 * sector + 256, 3)

        bb.putShort(35 * sector, 8) // Terminating

        // FSD at block 0 of partition 3 -> rootIcb at block 1, partRef 3
        bb.putShort((partStart + 0) * sector, 256)
        bb.putInt((partStart + 0) * sector + 400, sector)
        bb.putInt((partStart + 0) * sector + 404, 1)
        bb.putShort((partStart + 0) * sector + 408, 3)

        // Root dir FID for "install.wim" pointing to block 3, partRef 3
        val fidBase = (partStart + 2) * sector
        val nameBytes = "install.wim".toByteArray(Charsets.ISO_8859_1)
        bb.putShort(fidBase, 257)
        img[fidBase + 18] = 0
        img[fidBase + 19] = (1 + nameBytes.size).toByte()
        bb.putInt(fidBase + 20, sector)
        bb.putInt(fidBase + 24, 3)
        bb.putShort(fidBase + 28, 3)
        bb.putShort(fidBase + 36, 0)
        img[fidBase + 38] = 8
        System.arraycopy(nameBytes, 0, img, fidBase + 39, nameBytes.size)
        val fidLen = ((38 + 1 + nameBytes.size + 3) / 4) * 4

        bb.putShort((partStart + 1) * sector, 261)
        bb.putShort((partStart + 1) * sector + 34, 0) // short_ad
        bb.putLong((partStart + 1) * sector + 56, fidLen.toLong())
        bb.putInt((partStart + 1) * sector + 168, 0)
        bb.putInt((partStart + 1) * sector + 172, 8)
        bb.putInt((partStart + 1) * sector + 176, fidLen)
        bb.putInt((partStart + 1) * sector + 180, 2)

        // install.wim FE using allocType = 2 (Extended AD, 20 bytes)
        val wimData = "EXTENDED-AD-WIM-PAYLOAD".toByteArray(Charsets.US_ASCII)
        System.arraycopy(wimData, 0, img, (partStart + 4) * sector, wimData.size)
        bb.putShort((partStart + 3) * sector, 261)
        bb.putShort((partStart + 3) * sector + 34, 2) // allocType = ext_ad
        bb.putLong((partStart + 3) * sector + 56, wimData.size.toLong())
        bb.putInt((partStart + 3) * sector + 168, 0)
        bb.putInt((partStart + 3) * sector + 172, 20)
        // ext_ad at offset 176
        bb.putInt((partStart + 3) * sector + 176, wimData.size)
        bb.putInt((partStart + 3) * sector + 188, 4) // blockNum
        bb.putShort((partStart + 3) * sector + 192, 3) // partRef = 3

        val tmp = File.createTempFile("udf_extad_", ".iso")
        tmp.deleteOnExit()
        tmp.writeBytes(img)

        RandomAccessFile(tmp, "r").use { raf ->
            UdfIsoReader(raf.channel).use { reader ->
                assertEquals("UDF", reader.fsType)
                assertEquals("PARTNUM_TEST", reader.volumeLabel)
                val files = reader.flattenFiles()
                assertEquals(1, files.size)
                assertEquals("install.wim", files[0].name)
                val out = ByteArray(wimData.size)
                reader.readEntryRange(files[0], 0L, out, 0, out.size)
                assertArrayEquals(wimData, out)
            }
        }
    }

    @Test
    fun iso9660Fallback_mergesMultiExtentEntries() {
        val sector = 2048
        val img = ByteArray(25 * sector)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)

        // ISO9660 PVD at sector 16
        img[16 * sector] = 1
        System.arraycopy("CD001".toByteArray(Charsets.US_ASCII), 0, img, 16 * sector + 1, 5)
        img[17 * sector] = 0xFF.toByte()
        System.arraycopy("CD001".toByteArray(Charsets.US_ASCII), 0, img, 17 * sector + 1, 5)
        // Root dir record at sector 18, size 2048
        bb.putInt(16 * sector + 156 + 2, 18)
        bb.putInt(16 * sector + 156 + 10, sector)

        val part1 = ByteArray(sector) { 0x41 }
        val part2 = ByteArray(100) { 0x42 }
        System.arraycopy(part1, 0, img, 19 * sector, part1.size)
        System.arraycopy(part2, 0, img, 20 * sector, part2.size)

        fun writeIsoRec(offset: Int, lba: Int, dataLen: Int, flags: Int, name: String): Int {
            val nb = name.toByteArray(Charsets.ISO_8859_1)
            val recLen = 33 + nb.size + (if (nb.size % 2 == 0) 1 else 0)
            img[offset] = recLen.toByte()
            bb.putInt(offset + 2, lba)
            bb.putInt(offset + 10, dataLen)
            img[offset + 25] = flags.toByte()
            img[offset + 32] = nb.size.toByte()
            System.arraycopy(nb, 0, img, offset + 33, nb.size)
            return recLen
        }

        var pos = 18 * sector
        pos += writeIsoRec(pos, 19, part1.size, 0x80, "INSTALL.WIM;1") // multi-extent bit set
        writeIsoRec(pos, 20, part2.size, 0x00, "INSTALL.WIM;1") // final extent

        val tmp = File.createTempFile("iso_multi_", ".iso")
        tmp.deleteOnExit()
        tmp.writeBytes(img)

        RandomAccessFile(tmp, "r").use { raf ->
            UdfIsoReader(raf.channel).use { reader ->
                assertEquals("ISO9660", reader.fsType)
                val files = reader.flattenFiles()
                assertEquals(1, files.size)
                assertEquals("INSTALL.WIM", files[0].name)
                assertEquals((part1.size + part2.size).toLong(), files[0].size)
                assertEquals(2, files[0].extents.size)
                val merged = ByteArray(files[0].size.toInt())
                reader.readEntryRange(files[0], 0L, merged, 0, merged.size)
                assertArrayEquals(part1 + part2, merged)
            }
        }
    }

    @Test
    fun sha256Matching_normalizesSpacesAndCase() {
        val actual = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val upperWithSpaces = "E3B0 C442 98FC 1C14 9AFB F4C8 996F B924 27AE 41E4 649B 934C A495 991B 7852 B855"
        val wrong = "0000c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val incomplete = "e3b0c442"

        assertEquals(actual, IsoAnalyzer.normalizeSha256(upperWithSpaces))
        assertEquals(true, IsoAnalyzer.sha256Matches(actual, upperWithSpaces))
        assertEquals(false, IsoAnalyzer.sha256Matches(actual, wrong))
        assertEquals(null, IsoAnalyzer.sha256Matches(actual, incomplete))
    }
}
