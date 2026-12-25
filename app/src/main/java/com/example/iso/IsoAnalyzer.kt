package com.example.iso

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.model.Iso9660Info
import com.example.data.model.SelectedIsoInfo
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream

object IsoAnalyzer {

    suspend fun inspectSelectedFile(context: Context, uri: Uri): SelectedIsoInfo =
        withContext(Dispatchers.IO) {
            var fileName = "secili_imaj.iso"
            var sizeBytes = 0L

            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        fileName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

            if (sizeBytes <= 0L) {
                runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length > 0L) sizeBytes = afd.length
                    }
                }
            }

            val ext = fileName.substringAfterLast('.', "").lowercase()
            val isoInfo = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    parseHeader(stream, fileName)
                }
            }.getOrNull()

            SelectedIsoInfo(
                uriString = uri.toString(),
                fileName = fileName,
                sizeBytes = sizeBytes,
                extension = ext,
                iso9660 = isoInfo,
                isAnalyzing = false
            )
        }

    private fun parseHeader(input: InputStream, fileName: String): Iso9660Info {
        val headerSize = 40 * 1024
        val buf = ByteArray(headerSize)
        var totalRead = 0
        while (totalRead < headerSize) {
            val n = input.read(buf, totalRead, headerSize - totalRead)
            if (n <= 0) break
            totalRead += n
        }

        val hasMbrSignature = totalRead >= 512 &&
            (buf[510].toInt() and 0xFF) == 0x55 &&
            (buf[511].toInt() and 0xFF) == 0xAA

        val hasGptHeader = totalRead >= 520 &&
            String(buf, 512, 8, Charsets.US_ASCII) == "EFI PART"

        val pvdOffset = 16 * 2048
        val isIso9660 = totalRead >= pvdOffset + 2048 &&
            buf[pvdOffset] == 0x01.toByte() &&
            String(buf, pvdOffset + 1, 5, Charsets.US_ASCII) == "CD001"

        val volumeId = if (isIso9660) {
            String(buf, pvdOffset + 40, 32, Charsets.US_ASCII).trim()
        } else {
            ""
        }
        val systemId = if (isIso9660) {
            String(buf, pvdOffset + 8, 32, Charsets.US_ASCII).trim()
        } else {
            ""
        }
        val publisherId = if (isIso9660) {
            String(buf, pvdOffset + 318, 128, Charsets.US_ASCII).trim()
        } else {
            ""
        }
        val rawDate = if (isIso9660) {
            String(buf, pvdOffset + 813, 17, Charsets.US_ASCII).trim()
        } else {
            ""
        }
        val creationDate = if (rawDate.isNotEmpty()) Formatters.formatIsoDate(rawDate) else "Bilinmiyor"

        var isElTorito = false
        for (sector in 17..19) {
            val off = sector * 2048
            if (totalRead < off + 32) break
            if (buf[off] == 0x00.toByte() &&
                String(buf, off + 1, 5, Charsets.US_ASCII) == "CD001" &&
                String(buf, off + 7, 23, Charsets.US_ASCII).startsWith("EL TORITO")
            ) {
                isElTorito = true
                break
            }
        }

        val combinedText = "$fileName $volumeId $systemId $publisherId".lowercase()
        val isLikelyWindows = combinedText.contains("win11") ||
            combinedText.contains("win10") ||
            combinedText.contains("windows") ||
            combinedText.contains("cccoma") ||
            combinedText.contains("cena_") ||
            combinedText.contains("j_ccsa") ||
            combinedText.contains("ir5_")

        val osHint = when {
            isLikelyWindows -> "Windows Kurulum ISO"
            combinedText.contains("ubuntu") -> "Ubuntu Linux (Hybrid)"
            combinedText.contains("linuxmint") || combinedText.contains("mint") -> "Linux Mint"
            combinedText.contains("debian") -> "Debian Linux"
            combinedText.contains("arch") -> "Arch Linux"
            combinedText.contains("fedora") -> "Fedora Linux"
            combinedText.contains("kali") -> "Kali Linux"
            combinedText.contains("manjaro") -> "Manjaro Linux"
            combinedText.contains("pop") -> "Pop!_OS"
            combinedText.contains("proxmox") -> "Proxmox VE"
            combinedText.contains("pfsense") -> "pfSense"
            combinedText.contains("gparted") -> "GParted Live"
            combinedText.contains("rescue") -> "Kurtarma İmajı"
            combinedText.contains("hiren") -> "Hiren's BootCD"
            combinedText.contains("freedos") -> "FreeDOS"
            hasGptHeader && hasMbrSignature -> "Hybrid UEFI/BIOS İmaj"
            hasMbrSignature && isIso9660 -> "ISOHYBRID Önyüklenebilir"
            isIso9660 && isElTorito -> "Standart El Torito ISO"
            hasMbrSignature || hasGptHeader -> "Disk İmajı (.img)"
            else -> "Standart Veri Dosyası"
        }

        val isHybrid = hasMbrSignature || hasGptHeader
        return Iso9660Info(
            isValidIso9660 = isIso9660,
            volumeId = volumeId.ifBlank { "—" },
            systemId = systemId.ifBlank { "—" },
            publisherId = publisherId.ifBlank { "—" },
            creationDate = creationDate,
            isElToritoBootable = isElTorito,
            hasMbrSignature = hasMbrSignature,
            hasGptHeader = hasGptHeader,
            isHybridBootable = isHybrid,
            detectedOsHint = osHint,
            isLikelyWindowsIso = isLikelyWindows
        )
    }
}
