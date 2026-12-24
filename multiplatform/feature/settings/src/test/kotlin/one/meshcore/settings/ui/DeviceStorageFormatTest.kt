package one.meshcore.settings.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceStorageFormatTest {
    @Test
    fun formatStorageUsesBinaryKilobytes() {
        assertEquals("0 bytes / 0 bytes", formatStorage(usedKB = 0, totalKB = 0))
        assertEquals("0 bytes / 2 MB", formatStorage(usedKB = 0, totalKB = 2048))
        assertEquals("512 KB / 2 MB", formatStorage(usedKB = 512, totalKB = 2048))
        assertEquals("1.2 MB / 4 MB", formatStorage(usedKB = 1234, totalKB = 4096))
        assertEquals("1.5 GB / 2 GB", formatStorage(usedKB = 1572864, totalKB = 2097152))
    }

    @Test
    fun formatMemoryBytesScalesAndRoundsUnits() {
        val cases = listOf(
            512L to "512 bytes",
            1023L to "1023 bytes",
            1024L to "1 KB",
            1126L to "1.1 KB",
            1536L to "1.5 KB",
            1997L to "2 KB",
            10188L to "9.9 KB",
            10189L to "10 KB",
            10393L to "10 KB",
            1024L * 1024L to "1 MB",
            1024L * 1024L * 1024L to "1 GB",
            1610612736L to "1.5 GB",
            1024L * 1024L * 1024L * 1024L to "1 TB",
            1649267441664L to "1.5 TB",
            1024L * 1024L * 1024L * 1024L * 1024L to "1024 TB",
        )
        for ((bytes, expected) in cases) {
            assertEquals(expected, formatMemoryBytes(bytes), "bytes=$bytes")
        }
    }
}
