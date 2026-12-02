package com.zerogram.core.data.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadPathsTest {

    @Test
    fun sanitizeFileName_stripsTraversalAndInvalidChars() {
        assertEquals("passwd", DownloadPaths.sanitizeFileName("../../etc/passwd"))
        assertEquals("secret.pdf", DownloadPaths.sanitizeFileName("folder\\sub\\secret.pdf"))
        assertEquals("report_2026_final_.txt", DownloadPaths.sanitizeFileName("report:2026*final?.txt"))
        assertEquals("hidden", DownloadPaths.sanitizeFileName("..hidden"))
        assertEquals("zerogram_file", DownloadPaths.sanitizeFileName("   ...///  "))
    }
}
