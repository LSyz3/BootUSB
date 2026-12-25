package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected non-blank app_name", appName.isNotBlank())
  }

  @Test
  fun `bundled uefi-ntfs asset has valid 1 MiB FAT image header`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val bytes = context.assets.open("uefi-ntfs.img").use { it.readBytes() }
    assertEquals(1_048_576, bytes.size)
    assertEquals(0x55.toByte(), bytes[510])
    assertEquals(0xAA.toByte(), bytes[511])
    val fsType = String(bytes, 54, 8, Charsets.US_ASCII)
    assertTrue("Expected FAT12/FAT signature in uefi-ntfs.img, got '$fsType'", fsType.startsWith("FAT12") || fsType.startsWith("FAT"))
  }
}
