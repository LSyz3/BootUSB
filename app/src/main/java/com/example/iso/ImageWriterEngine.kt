package com.example.iso

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.provider.DocumentsContract
import com.example.data.model.OperationPhase
import com.example.data.model.SelectedIsoInfo
import com.example.data.model.TargetFolderInfo
import com.example.data.model.WriteProgressState
import com.example.hardware.UsbMassStorageDriver
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

object ImageWriterEngine {

    /**
     * Automatically picks an optimal transfer block size aligned to the device sector size.
     */
    internal fun chooseAutoBlockSizeBytes(capacityBytes: Long, fileSizeBytes: Long, sectorSize: Int): Int {
        val safeSector = sectorSize.coerceAtLeast(512)
        val raw = when {
            capacityBytes in 1L..(8L * 1024L * 1024L * 1024L) -> 128 * 1024
            fileSizeBytes > 2L * 1024L * 1024L * 1024L -> 256 * 1024
            else -> 256 * 1024
        }
        return ((raw / safeSector).coerceAtLeast(1)) * safeSector
    }

    /**
     * Writes an ISO/IMG file directly to an OTG USB Mass Storage drive sector-by-sector (Rufus DD mode).
     */
    suspend fun writeRawDd(
        context: Context,
        usbManager: UsbManager,
        usbDevice: UsbDevice,
        iso: SelectedIsoInfo,
        onState: (WriteProgressState) -> Unit
    ): WriteProgressState = withContext(Dispatchers.IO) {
        val logs = mutableListOf<String>()
        fun log(msg: String) {
            logs.add("[${Formatters.nowTimeStamp()}] $msg")
            if (logs.size > 120) logs.removeAt(0)
        }

        val startTime = System.currentTimeMillis()
        val totalBytes = iso.sizeBytes
        val uri = Uri.parse(iso.uriString)
        var currentPhase = OperationPhase.PREPARING
        var writtenBytes = 0L

        log("DD / Ham Yazma başlatıldı: ${iso.fileName}")
        onState(
            WriteProgressState(
                phase = OperationPhase.PREPARING,
                totalBytes = totalBytes,
                statusMessage = "USB Mass Storage arayüzü açılıyor…",
                logLines = logs.toList()
            )
        )

        var driver: UsbMassStorageDriver? = null
        try {
            driver = UsbMassStorageDriver.open(usbManager, usbDevice)
            val info = driver.probeDeviceInfo()
            val blockSize = info.blockSizeBytes
            val chunkSize = chooseAutoBlockSizeBytes(info.capacityBytes, totalBytes, blockSize)
            log("Aygıt hazır: ${info.vendor} ${info.product} (${Formatters.formatBytes(info.capacityBytes)}, sektör=${blockSize}B, blok=${chunkSize / 1024}KB)")

            if (totalBytes > 0L && totalBytes > info.capacityBytes) {
                throw IOException(
                    "İmaj boyutu (${Formatters.formatBytes(totalBytes)}) USB bellek kapasitesinden (${Formatters.formatBytes(info.capacityBytes)}) büyük!"
                )
            }

            currentPhase = OperationPhase.WRITING
            val buffer = ByteArray(chunkSize)
            val writeStart = System.currentTimeMillis()
            var lastUiUpdate = 0L
            var currentLba = 0L

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IOException("ISO dosyası okunamadı.")

            inputStream.use { stream ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    var filled = 0
                    while (filled < chunkSize) {
                        val read = stream.read(buffer, filled, chunkSize - filled)
                        if (read <= 0) break
                        filled += read
                    }
                    if (filled <= 0) break

                    val paddedLen = if (filled % blockSize == 0) {
                        filled
                    } else {
                        val next = ((filled / blockSize) + 1) * blockSize
                        java.util.Arrays.fill(buffer, filled, next, 0.toByte())
                        next
                    }

                    driver.writeBlocks(currentLba, buffer, paddedLen)
                    currentLba += (paddedLen / blockSize).toLong()
                    writtenBytes += filled

                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate >= 160L || (totalBytes > 0 && writtenBytes >= totalBytes)) {
                        val elapsedSec = ((now - writeStart) / 1000.0).coerceAtLeast(0.1)
                        val speed = writtenBytes / elapsedSec
                        val progress = if (totalBytes > 0) (writtenBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
                        val eta = if (speed > 1.0 && totalBytes > writtenBytes) {
                            ((totalBytes - writtenBytes) / speed).toLong()
                        } else {
                            null
                        }
                        onState(
                            WriteProgressState(
                                phase = OperationPhase.WRITING,
                                progress = progress,
                                bytesProcessed = writtenBytes,
                                totalBytes = totalBytes,
                                speedBytesPerSec = speed,
                                elapsedSeconds = (now - startTime) / 1000L,
                                etaSeconds = eta,
                                statusMessage = "Sektör LBA $currentLba yazılıyor…",
                                logLines = logs.toList()
                            )
                        )
                        lastUiUpdate = now
                    }
                }
            }

            driver.syncCache()
            val totalSec = ((System.currentTimeMillis() - startTime) / 1000L).coerceAtLeast(1L)
            val avgSpeed = writtenBytes.toDouble() / totalSec.toDouble()
            log("İşlem tamamlandı! Toplam süre: ${Formatters.formatDuration(totalSec)}.")

            WriteProgressState(
                phase = OperationPhase.COMPLETED,
                progress = 1f,
                bytesProcessed = writtenBytes,
                totalBytes = writtenBytes,
                speedBytesPerSec = avgSpeed,
                elapsedSeconds = totalSec,
                statusMessage = "USB bellek önyüklemeye hazır!",
                logLines = logs.toList()
            ).also(onState)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            log("İşlem kullanıcı tarafından iptal edildi (aşama: $currentPhase).")
            WriteProgressState(
                phase = OperationPhase.CANCELLED,
                progress = if (totalBytes > 0) (writtenBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                bytesProcessed = writtenBytes,
                totalBytes = totalBytes,
                elapsedSeconds = (System.currentTimeMillis() - startTime) / 1000L,
                statusMessage = "Yazma işlemi iptal edildi.",
                logLines = logs.toList()
            ).also(onState)
        } catch (e: Exception) {
            log("HATA: ${e.message ?: "Bilinmeyen G/Ç hatası"}")
            WriteProgressState(
                phase = OperationPhase.ERROR,
                progress = if (totalBytes > 0) (writtenBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                bytesProcessed = writtenBytes,
                totalBytes = totalBytes,
                elapsedSeconds = (System.currentTimeMillis() - startTime) / 1000L,
                statusMessage = "Yazma sırasında hata oluştu.",
                errorDetail = e.message ?: "Bilinmeyen USB hatası",
                logLines = logs.toList()
            ).also(onState)
        } finally {
            runCatching { driver?.close() }
        }
    }

    /**
     * Copies an ISO/IMG file directly to a user-selected USB/Ventoy folder via SAF.
     */
    suspend fun copyViaSaf(
        context: Context,
        folder: TargetFolderInfo,
        iso: SelectedIsoInfo,
        onState: (WriteProgressState) -> Unit
    ): WriteProgressState = withContext(Dispatchers.IO) {
        val logs = mutableListOf<String>()
        fun log(msg: String) {
            logs.add("[${Formatters.nowTimeStamp()}] $msg")
            if (logs.size > 120) logs.removeAt(0)
        }

        val startTime = System.currentTimeMillis()
        val totalBytes = iso.sizeBytes
        var copiedBytes = 0L

        log("Ventoy / SAF kopyalama başlatıldı → ${folder.displayName}")
        onState(
            WriteProgressState(
                phase = OperationPhase.PREPARING,
                totalBytes = totalBytes,
                statusMessage = "Hedef klasörde dosya oluşturuluyor…",
                logLines = logs.toList()
            )
        )

        var createdDocUri: Uri? = null
        try {
            val treeUri = Uri.parse(folder.treeUriString)
            val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val mimeType = if (iso.extension == "iso") "application/x-iso9660-image" else "application/octet-stream"
            val targetUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                mimeType,
                iso.fileName
            ) ?: throw IOException("Hedef klasörde dosya oluşturulamadı. Yazma iznini kontrol edin.")
            createdDocUri = targetUri
            log("Hedef dosya oluşturuldu: ${iso.fileName}")

            val sourceUri = Uri.parse(iso.uriString)
            val autoBufferSize = if (totalBytes > 2L * 1024L * 1024L * 1024L) 512 * 1024 else 256 * 1024
            val buffer = ByteArray(autoBufferSize)
            var lastUiUpdate = 0L
            val copyStart = System.currentTimeMillis()

            val inStream = context.contentResolver.openInputStream(sourceUri)
                ?: throw IOException("Kaynak ISO dosyası açılamadı.")
            val outStream = context.contentResolver.openOutputStream(targetUri, "w")
                ?: throw IOException("Hedef dosya yazma akışı açılamadı.")

            inStream.use { input ->
                outStream.use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copiedBytes += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 160L || (totalBytes > 0 && copiedBytes >= totalBytes)) {
                            val elapsedSec = ((now - copyStart) / 1000.0).coerceAtLeast(0.1)
                            val speed = copiedBytes / elapsedSec
                            val progress = if (totalBytes > 0) (copiedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
                            val eta = if (speed > 1.0 && totalBytes > copiedBytes) {
                                ((totalBytes - copiedBytes) / speed).toLong()
                            } else {
                                null
                            }
                            onState(
                                WriteProgressState(
                                    phase = OperationPhase.WRITING,
                                    progress = progress,
                                    bytesProcessed = copiedBytes,
                                    totalBytes = totalBytes,
                                    speedBytesPerSec = speed,
                                    elapsedSeconds = (now - startTime) / 1000L,
                                    etaSeconds = eta,
                                    statusMessage = "Hedef klasöre kopyalanıyor…",
                                    logLines = logs.toList()
                                )
                            )
                            lastUiUpdate = now
                        }
                    }
                    output.flush()
                }
            }

            val totalSec = ((System.currentTimeMillis() - startTime) / 1000L).coerceAtLeast(1L)
            val avgSpeed = copiedBytes.toDouble() / totalSec.toDouble()
            log("SAF kopyalama tamamlandı (${Formatters.formatDuration(totalSec)}).")

            WriteProgressState(
                phase = OperationPhase.COMPLETED,
                progress = 1f,
                bytesProcessed = copiedBytes,
                totalBytes = copiedBytes,
                speedBytesPerSec = avgSpeed,
                elapsedSeconds = totalSec,
                statusMessage = "Dosya hedef klasöre başarıyla kopyalandı!",
                logLines = logs.toList()
            ).also(onState)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            if (createdDocUri != null) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdDocUri) }
            }
            log("Kopyalama kullanıcı tarafından iptal edildi.")
            WriteProgressState(
                phase = OperationPhase.CANCELLED,
                progress = if (totalBytes > 0) (copiedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                bytesProcessed = copiedBytes,
                totalBytes = totalBytes,
                elapsedSeconds = (System.currentTimeMillis() - startTime) / 1000L,
                statusMessage = "Kopyalama iptal edildi.",
                logLines = logs.toList()
            ).also(onState)
        } catch (e: Exception) {
            log("HATA: ${e.message ?: "Kopyalama hatası"}")
            WriteProgressState(
                phase = OperationPhase.ERROR,
                progress = if (totalBytes > 0) (copiedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                bytesProcessed = copiedBytes,
                totalBytes = totalBytes,
                elapsedSeconds = (System.currentTimeMillis() - startTime) / 1000L,
                statusMessage = "Kopyalama başarısız oldu.",
                errorDetail = e.message ?: "Bilinmeyen dosya hatası",
                logLines = logs.toList()
            ).also(onState)
        }
    }
}
