package com.example.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object Formatters {
    private val dateTimeFormat = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.forLanguageTag("tr-TR"))
    private val timeOnlyFormat = SimpleDateFormat("HH:mm:ss", Locale.forLanguageTag("tr-TR"))

    fun formatBytes(bytes: Long): String {
        val b = abs(bytes)
        if (b < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (abs(kb) < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (abs(mb) < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        if (abs(gb) < 1024.0) return String.format(Locale.US, "%.2f GB", gb)
        val tb = gb / 1024.0
        return String.format(Locale.US, "%.2f TB", tb)
    }

    fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 0.0) return "0.0 MB/s"
        val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
        return if (mbPerSec >= 1.0) {
            String.format(Locale.US, "%.1f MB/s", mbPerSec)
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        }
    }

    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hrs = safe / 3600
        val mins = (safe % 3600) / 60
        val secs = safe % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d sa %02d dk %02d sn", hrs, mins, secs)
        } else if (mins > 0) {
            String.format(Locale.US, "%d dk %02d sn", mins, secs)
        } else {
            String.format(Locale.US, "%d sn", secs)
        }
    }

    fun formatTimestamp(timestamp: Long): String = dateTimeFormat.format(Date(timestamp))

    fun nowTimeStamp(): String = timeOnlyFormat.format(Date())

    fun bytesToHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    fun formatIsoDate(raw: String): String {
        val trimmed = raw.trim().take(14)
        if (trimmed.length < 8 || !trimmed.take(8).all { it.isDigit() }) return "Bilinmiyor"
        val y = trimmed.substring(0, 4)
        val m = trimmed.substring(4, 6)
        val d = trimmed.substring(6, 8)
        return if (trimmed.length >= 12) {
            val hh = trimmed.substring(8, 10)
            val mm = trimmed.substring(10, 12)
            "$d.$m.$y $hh:$mm"
        } else {
            "$d.$m.$y"
        }
    }
}
