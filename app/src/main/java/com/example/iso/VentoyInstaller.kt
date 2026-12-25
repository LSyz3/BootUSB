package com.example.iso

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import com.example.data.model.FormatClusterSize
import com.example.data.model.PartitionTableSummary
import com.example.hardware.UsbFormatter
import com.example.hardware.UsbMassStorageDriver
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Arrays
import java.util.zip.ZipInputStream

/**
 * Pure-Kotlin Ventoy multiboot USB installer using official Ventoy release archives
 * (`boot/boot.img`, `boot/core.img.xz`, and `ventoy/ventoy.disk.img.xz`).
 *
 * Installs the universal MBR layout (Legacy BIOS + UEFI):
 * - LBA 0: `boot.img` (bytes 0..439) + 4-byte disk signature + MBR partition table + 0xAA55
 * - LBA 1..2047: decompressed GRUB2 `core.img`
 * - Partition 1 (LBA 2048..part2Start-1, type 0x07, active): exFAT volume labeled "Ventoy"
 * - Partition 2 (part2Start, 65536 sectors = 32 MiB, type 0xEF): decompressed VTOYEFI image
 */
object VentoyInstaller {

    const val SECTOR_SIZE = 512
    const val PART1_START_LBA = 2048L
    const val VENTOY_EFI_SECTORS = 65536L // Exact 32 MiB
    const val VENTOY_EFI_BYTES = VENTOY_EFI_SECTORS * SECTOR_SIZE.toLong()
    const val MAX_CORE_IMG_BYTES = 2047 * SECTOR_SIZE
    private const val MIN_DISK_SECTORS = 262144L // ~128 MiB minimum
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/ventoy/Ventoy/releases/latest"
    private const val FALLBACK_DOWNLOAD_URL =
        "https://github.com/ventoy/Ventoy/releases/download/v1.1.19/ventoy-1.1.19-windows.zip"
    private const val FALLBACK_VERSION = "v1.1.19"

    data class VentoyMbrLayout(
        val part1StartLba: Long,
        val part1Sectors: Long,
        val part2StartLba: Long,
        val part2Sectors: Long
    )

    data class VentoyAssets(
        val bootImg: ByteArray,
        val coreImg: ByteArray,
        val efiImageFile: File,
        val versionHint: String?
    )

    data class InstallResult(
        val version: String,
        val totalCapacityBytes: Long,
        val dataPartitionBytes: Long,
        val durationSeconds: Long
    )

    internal fun computeVentoyMbrLayout(totalBlocks: Long): VentoyMbrLayout {
        if (totalBlocks > 0xFFFFFFFFL) {
            throw IOException("2 TB üzeri diskler Ventoy MBR düzenini desteklemez.")
        }
        if (totalBlocks < MIN_DISK_SECTORS) {
            throw IOException("USB bellek Ventoy için çok küçük (en az 128 MB gerekli).")
        }
        val part2Start = ((totalBlocks - VENTOY_EFI_SECTORS) / 8L) * 8L
        val part1Sectors = part2Start - PART1_START_LBA
        if (part1Sectors < 65536L) {
            throw IOException("USB bellek kapasitesi Ventoy veri bölümü için yetersiz.")
        }
        return VentoyMbrLayout(
            part1StartLba = PART1_START_LBA,
            part1Sectors = part1Sectors,
            part2StartLba = part2Start,
            part2Sectors = VENTOY_EFI_SECTORS
        )
    }

    internal fun buildVentoyMbrSector(
        bootImg: ByteArray,
        layout: VentoyMbrLayout,
        diskSignature: Int
    ): ByteArray {
        require(bootImg.size >= 440) { "boot.img boyutu en az 440 bayt olmalıdır." }
        val mbr = ByteArray(SECTOR_SIZE)
        System.arraycopy(bootImg, 0, mbr, 0, 440)
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(440, diskSignature)
        bb.putShort(444, 0)

        // Entry 1: Main exFAT data partition ("Ventoy"), active/bootable, type 0x07
        writeMbrEntry(
            mbr = mbr,
            offset = 446,
            status = 0x80,
            type = 0x07,
            startLba = layout.part1StartLba,
            sectors = layout.part1Sectors
        )

        // Entry 2: VTOYEFI partition (32 MiB), type 0xEF
        writeMbrEntry(
            mbr = mbr,
            offset = 462,
            status = 0x00,
            type = 0xEF,
            startLba = layout.part2StartLba,
            sectors = layout.part2Sectors
        )

        mbr[510] = 0x55.toByte()
        mbr[511] = 0xAA.toByte()
        return mbr
    }

    private fun writeMbrEntry(
        mbr: ByteArray,
        offset: Int,
        status: Int,
        type: Int,
        startLba: Long,
        sectors: Long
    ) {
        mbr[offset] = status.toByte()
        // Use LBA sentinel CHS bytes for modern BIOS compatibility
        mbr[offset + 1] = 0xFE.toByte()
        mbr[offset + 2] = 0xFF.toByte()
        mbr[offset + 3] = 0xFF.toByte()
        mbr[offset + 4] = type.toByte()
        mbr[offset + 5] = 0xFE.toByte()
        mbr[offset + 6] = 0xFF.toByte()
        mbr[offset + 7] = 0xFF.toByte()
        val bb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(offset + 8, (startLba and 0xFFFFFFFFL).toInt())
        bb.putInt(offset + 12, (sectors and 0xFFFFFFFFL).toInt())
    }

    /**
     * Best-effort check whether an already-probed USB drive carries a Ventoy-like MBR layout
     * (MBR with Partition 1 type 0x07/exFAT and Partition 2 type 0xEF ~32 MiB).
     */
    fun isVentoyLayout(table: PartitionTableSummary?): Boolean {
        if (table == null || table.scheme != "MBR" || table.entries.size < 2) return false
        val p1 = table.entries[0]
        val p2 = table.entries[1]
        val p1Ok = p1.typeLabel.contains("0x07", ignoreCase = true) ||
            p1.typeLabel.contains("NTFS", ignoreCase = true) ||
            p1.typeLabel.contains("exFAT", ignoreCase = true)
        val p2TypeOk = p2.typeLabel.contains("0xEF", ignoreCase = true) ||
            p2.typeLabel.contains("EFI", ignoreCase = true)
        val p2SizeOk = p2.sizeBytes in (28L * 1024L * 1024L)..(36L * 1024L * 1024L)
        return p1Ok && p2TypeOk && p2SizeOk
    }

    /**
     * Downloads the latest official Ventoy Windows release archive from GitHub and extracts
     * `boot.img`, `core.img`, and `ventoy.disk.img` into app cache.
     */
    suspend fun installFromLatestRelease(
        context: Context,
        usbManager: UsbManager,
        usbDevice: UsbDevice,
        onProgress: (Float, String, String?) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        val tempZip = File(context.cacheDir, "ventoy_download.zip")
        val efiTemp = File(context.cacheDir, "ventoy_efi.img")
        try {
            onProgress(0.02f, "Resmi Ventoy sürümü kontrol ediliyor…", "GitHub Releases sorgulanıyor…")
            val (downloadUrl, version) = resolveLatestReleaseUrl()
            onProgress(0.05f, "Ventoy $version indiriliyor…", "İndirme başlatıldı: $downloadUrl")

            downloadFile(downloadUrl, tempZip) { pct, received, total ->
                val scaled = 0.05f + pct * 0.35f
                val sizeLabel = if (total > 0L) {
                    "${Formatters.formatBytes(received)} / ${Formatters.formatBytes(total)}"
                } else {
                    Formatters.formatBytes(received)
                }
                onProgress(scaled, "Ventoy $version indiriliyor… $sizeLabel", null)
            }
            onProgress(0.41f, "Ventoy arşivi açılıyor…", "Arşiv indirildi (${Formatters.formatBytes(tempZip.length())}).")

            val assets = FileInputStream(tempZip).use { fis ->
                extractAssetsFromZip(fis, efiTemp, version)
            }
            installAssetsToUsb(
                usbManager = usbManager,
                usbDevice = usbDevice,
                assets = assets,
                progressStart = 0.50f,
                onProgress = onProgress
            )
        } finally {
            runCatching { tempZip.delete() }
            runCatching { efiTemp.delete() }
        }
    }

    /**
     * Installs Ventoy from a user-selected official `ventoy-*-windows.zip` archive via SAF.
     */
    suspend fun installFromLocalZip(
        context: Context,
        zipUri: Uri,
        zipDisplayName: String,
        usbManager: UsbManager,
        usbDevice: UsbDevice,
        onProgress: (Float, String, String?) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        val efiTemp = File(context.cacheDir, "ventoy_efi_local.img")
        try {
            val versionHint = Regex("""ventoy-([0-9]+\.[0-9]+\.[0-9]+)""", RegexOption.IGNORE_CASE)
                .find(zipDisplayName)?.groupValues?.getOrNull(1)?.let { "v$it" } ?: "Yerel Paket"

            onProgress(0.05f, "Ventoy ZIP arşivi açılıyor…", "Paket okunuyor: $zipDisplayName")
            val input = context.contentResolver.openInputStream(zipUri)
                ?: throw IOException("Seçilen Ventoy ZIP dosyası açılamadı.")
            val assets = input.use { extractAssetsFromZip(it, efiTemp, versionHint) }
            onProgress(0.25f, "Ventoy bileşenleri hazır.", "boot.img, core.img ve VTOYEFI çıkarıldı.")

            installAssetsToUsb(
                usbManager = usbManager,
                usbDevice = usbDevice,
                assets = assets,
                progressStart = 0.28f,
                onProgress = onProgress
            )
        } finally {
            runCatching { efiTemp.delete() }
        }
    }

    internal fun extractAssetsFromZip(
        zipStream: InputStream,
        efiOutputFile: File,
        versionHint: String?
    ): VentoyAssets {
        var bootImg: ByteArray? = null
        var coreImg: ByteArray? = null
        var hasEfiImg = false

        ZipInputStream(zipStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val norm = entry.name.replace('\\', '/').lowercase()
                    when {
                        norm.endsWith("/boot/boot.img") || norm == "boot/boot.img" -> {
                            bootImg = readAllBytesCapped(zis, 64 * 1024)
                        }
                        norm.endsWith("/boot/core.img.xz") || norm == "boot/core.img.xz" -> {
                            coreImg = decompressXzToBytes(zis, MAX_CORE_IMG_BYTES)
                        }
                        norm.endsWith("/ventoy/ventoy.disk.img.xz") || norm == "ventoy/ventoy.disk.img.xz" -> {
                            decompressXzToFile(zis, efiOutputFile, VENTOY_EFI_BYTES)
                            hasEfiImg = true
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        val finalBoot = bootImg ?: throw IOException(
            "Arşivde 'boot/boot.img' bulunamadı. Lütfen resmi Ventoy Windows ZIP paketini (ventoy-x.x.xx-windows.zip) kullanın."
        )
        val finalCore = coreImg ?: throw IOException(
            "Arşivde 'boot/core.img.xz' bulunamadı. Lütfen resmi Ventoy Windows ZIP paketini kullanın."
        )
        if (!hasEfiImg || !efiOutputFile.exists() || efiOutputFile.length() == 0L) {
            throw IOException(
                "Arşivde 'ventoy/ventoy.disk.img.xz' bulunamadı. Lütfen resmi Ventoy Windows ZIP paketini kullanın."
            )
        }
        if (finalBoot.size < 440) {
            throw IOException("boot.img geçersiz boyutta (${finalBoot.size} bayt).")
        }
        if (finalCore.size > MAX_CORE_IMG_BYTES) {
            throw IOException("core.img 1 MB boşluk sınırını aşıyor (${finalCore.size} bayt).")
        }

        return VentoyAssets(
            bootImg = finalBoot,
            coreImg = finalCore,
            efiImageFile = efiOutputFile,
            versionHint = versionHint
        )
    }

    private suspend fun installAssetsToUsb(
        usbManager: UsbManager,
        usbDevice: UsbDevice,
        assets: VentoyAssets,
        progressStart: Float,
        onProgress: (Float, String, String?) -> Unit
    ): InstallResult {
        val startMs = System.currentTimeMillis()
        val span = (0.98f - progressStart).coerceAtLeast(0.1f)
        fun mapProgress(fraction: Float): Float = (progressStart + fraction.coerceIn(0f, 1f) * span)

        var driver: UsbMassStorageDriver? = null
        try {
            onProgress(mapProgress(0.02f), "USB bellek açılıyor…", "USB Mass Storage bağlantısı kuruluyor…")
            driver = UsbMassStorageDriver.open(usbManager, usbDevice)
            val info = driver.probeDeviceInfo()
            if (info.blockSizeBytes != SECTOR_SIZE) {
                throw IOException("Desteklenmeyen sektör boyutu: ${info.blockSizeBytes} bayt (512 bekleniyor).")
            }

            val layout = computeVentoyMbrLayout(info.blockCount)
            onProgress(
                mapProgress(0.06f),
                "Eski bölüm tablosu temizleniyor…",
                "Düzen: MBR • P1=${Formatters.formatBytes(layout.part1Sectors * SECTOR_SIZE)} (exFAT) • P2=32 MB (VTOYEFI)"
            )
            currentCoroutineContext().ensureActive()
            driver.wipeFirstMegabyte { p ->
                onProgress(mapProgress(0.06f + p * 0.08f), "İlk 1 MB sıfırlanıyor…", null)
            }

            // Format Partition 1 as exFAT labeled "Ventoy"
            onProgress(mapProgress(0.15f), "Ventoy veri bölümü (exFAT) hazırlanıyor…", "Bölüm 1 exFAT olarak biçimlendiriliyor…")
            UsbFormatter.formatExfatPartitionRange(
                driver = driver,
                partStartLba = layout.part1StartLba,
                volumeLength = layout.part1Sectors,
                labelClean = "Ventoy",
                clusterSize = FormatClusterSize.AUTO
            ) { p, msg ->
                onProgress(mapProgress(0.15f + p * 0.25f), msg, null)
            }

            // Write 32 MiB VTOYEFI image to Partition 2
            onProgress(mapProgress(0.42f), "VTOYEFI önyükleme bölümü yazılıyor (32 MB)…", "VTOYEFI LBA ${layout.part2StartLba} konumuna yazılıyor…")
            val chunkBytes = 128 * 1024 // 128 KiB (256 sectors)
            val buf = ByteArray(chunkBytes)
            var currentLba = layout.part2StartLba
            var writtenTotal = 0L
            val efiFileSize = assets.efiImageFile.length().coerceAtMost(VENTOY_EFI_BYTES)

            FileInputStream(assets.efiImageFile).use { fis ->
                while (writtenTotal < VENTOY_EFI_BYTES) {
                    currentCoroutineContext().ensureActive()
                    val remainingCap = (VENTOY_EFI_BYTES - writtenTotal).coerceAtMost(chunkBytes.toLong()).toInt()
                    var filled = 0
                    while (filled < remainingCap) {
                        val n = fis.read(buf, filled, remainingCap - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled <= 0) break
                    val padded = if (filled % SECTOR_SIZE == 0) {
                        filled
                    } else {
                        val next = ((filled / SECTOR_SIZE) + 1) * SECTOR_SIZE
                        Arrays.fill(buf, filled, next, 0.toByte())
                        next
                    }
                    driver.writeBlocks(currentLba, buf, padded)
                    currentLba += (padded / SECTOR_SIZE).toLong()
                    writtenTotal += padded
                    val frac = (writtenTotal.toFloat() / efiFileSize.coerceAtLeast(1L)).coerceIn(0f, 1f)
                    onProgress(mapProgress(0.42f + frac * 0.45f), "VTOYEFI yazılıyor… ${(frac * 100).toInt()}%", null)
                }
            }

            // Write GRUB2 core.img verbatim starting at LBA 1
            onProgress(mapProgress(0.89f), "GRUB2 core.img yazılıyor…", "core.img (${assets.coreImg.size} B) LBA 1 konumuna yazılıyor…")
            currentCoroutineContext().ensureActive()
            val corePaddedLen = ((assets.coreImg.size + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE
            val corePadded = ByteArray(corePaddedLen)
            System.arraycopy(assets.coreImg, 0, corePadded, 0, assets.coreImg.size)
            val coreChunk = 64 * 1024
            var coreOff = 0
            while (coreOff < corePaddedLen) {
                val len = (corePaddedLen - coreOff).coerceAtMost(coreChunk)
                val slice = corePadded.copyOfRange(coreOff, coreOff + len)
                driver.writeBlocks(1L + (coreOff / SECTOR_SIZE).toLong(), slice, len)
                coreOff += len
            }

            // Write MBR sector 0 (boot.img + partition table + random disk signature)
            onProgress(mapProgress(0.95f), "Ventoy MBR önyükleme sektörü yazılıyor…", "MBR (boot.img) LBA 0 konumuna yazılıyor…")
            val diskSig = SecureRandom().nextInt().let { if (it == 0) 0x56544F59 else it }
            val mbr = buildVentoyMbrSector(assets.bootImg, layout, diskSig)
            driver.writeBlocks(0L, mbr, SECTOR_SIZE)

            onProgress(mapProgress(0.98f), "Önbellek diske yazılıyor…", "SCSI SYNCHRONIZE CACHE çalıştırılıyor…")
            driver.syncCache()

            val dur = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
            val version = assets.versionHint ?: FALLBACK_VERSION
            onProgress(1f, "Ventoy $version kurulumu tamamlandı!", "Ventoy kurulumu BAŞARILI (${dur} sn). Artık ISO dosyalarını 'Ventoy' bölümüne kopyalayabilirsiniz.")
            return InstallResult(
                version = version,
                totalCapacityBytes = info.capacityBytes,
                dataPartitionBytes = layout.part1Sectors * SECTOR_SIZE,
                durationSeconds = dur
            )
        } finally {
            runCatching { driver?.close() }
        }
    }

    private fun resolveLatestReleaseUrl(): Pair<String, String> {
        return try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "BootUSB-Android")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    return FALLBACK_DOWNLOAD_URL to FALLBACK_VERSION
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", FALLBACK_VERSION)
                val assets = json.optJSONArray("assets") ?: return FALLBACK_DOWNLOAD_URL to FALLBACK_VERSION
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    if (name.endsWith("-windows.zip", ignoreCase = true) && url.startsWith("https://")) {
                        return url to tag
                    }
                }
                FALLBACK_DOWNLOAD_URL to FALLBACK_VERSION
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            FALLBACK_DOWNLOAD_URL to FALLBACK_VERSION
        }
    }

    private suspend fun downloadFile(
        initialUrl: String,
        dest: File,
        onProgress: (Float, Long, Long) -> Unit
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        var conn: HttpURLConnection
        while (true) {
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "BootUSB-Android")
            }
            val code = conn.responseCode
            if (code in 301..308 && redirects < 5) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Geçersiz yönlendirme adresi.")
                currentUrl = loc
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("Ventoy indirilemedi (HTTP $code). İnternet bağlantınızı kontrol edin veya yerel ZIP seçin.")
            }
            break
        }

        try {
            val total = conn.contentLengthLong
            var received = 0L
            var lastUpdate = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        received += n
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 160L || (total > 0L && received >= total)) {
                            val pct = if (total > 0L) (received.toFloat() / total).coerceIn(0f, 1f) else 0f
                            onProgress(pct, received, total)
                            lastUpdate = now
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readAllBytesCapped(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Arşiv dosyası beklenen boyutu aştı.")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decompressXzToBytes(zipEntryStream: InputStream, maxBytes: Int): ByteArray {
        // Wrap so XZInputStream.close() doesn't prematurely close the parent ZipInputStream
        val nonClosing = object : InputStream() {
            override fun read(): Int = zipEntryStream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = zipEntryStream.read(b, off, len)
            override fun close() {}
        }
        return XZInputStream(nonClosing).use { xz ->
            readAllBytesCapped(xz, maxBytes)
        }
    }

    private fun decompressXzToFile(zipEntryStream: InputStream, dest: File, maxBytes: Long) {
        val nonClosing = object : InputStream() {
            override fun read(): Int = zipEntryStream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = zipEntryStream.read(b, off, len)
            override fun close() {}
        }
        val buf = ByteArray(64 * 1024)
        var total = 0L
        XZInputStream(nonClosing).use { xz ->
            FileOutputStream(dest).use { out ->
                while (true) {
                    val n = xz.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException("ventoy.disk.img beklenen 32 MB boyutunu aştı.")
                    }
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
    }
}
