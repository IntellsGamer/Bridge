package dev.idebugger.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageWarningTest {
    private val mb = 1024L * 1024

    @Test fun fitsAboveHeadroomNoWarning() {
        assertFalse(storageWarningNeeded(500 * mb, 1000 * mb, 200 * mb))
    }
    @Test fun exactlyAtFloorNoWarning() {
        assertFalse(storageWarningNeeded(800 * mb, 1000 * mb, 200 * mb))
    }
    @Test fun oneByteOverWarns() {
        assertTrue(storageWarningNeeded(800 * mb + 1, 1000 * mb, 200 * mb))
    }
    @Test fun sixGbIntoSmallFreeWarns() {
        assertTrue(storageWarningNeeded(6L * 1024 * mb, 3800 * mb, 200 * mb))
    }
    @Test fun unknownFreeNeverWarns() {
        assertFalse(storageWarningNeeded(Long.MAX_VALUE / 2, null, 200 * mb))
    }
    @Test fun headroomOffStillWarnsWhenItCannotFit() {
        assertTrue(storageWarningNeeded(1001 * mb, 1000 * mb, 0))
        assertFalse(storageWarningNeeded(1000 * mb, 1000 * mb, 0))
    }
    @Test fun alreadyBelowHeadroomWarns() {
        assertTrue(storageWarningNeeded(1, 100 * mb, 200 * mb))
    }
}
