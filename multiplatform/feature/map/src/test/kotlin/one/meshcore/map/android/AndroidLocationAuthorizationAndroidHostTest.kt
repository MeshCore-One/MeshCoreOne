package one.meshcore.map.android

import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.hasBeenRequested
import one.meshcore.map.isAuthorized
import one.meshcore.map.isDenied
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidLocationAuthorizationAndroidHostTest {
    @Test
    fun preciseGrantAuthorizes() {
        val status = locationAuthorizationStatus(fineGranted = true, coarseGranted = true)
        assertEquals(LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE, status)
        assertTrue(status.isAuthorized)
    }

    @Test
    fun approximateOnlyGrantAuthorizes() {
        val status = locationAuthorizationStatus(fineGranted = false, coarseGranted = true)
        assertEquals(LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE, status)
        assertTrue(status.isAuthorized)
    }

    @Test
    fun fineOnlyGrantAuthorizes() {
        val status = locationAuthorizationStatus(fineGranted = true, coarseGranted = false)
        assertEquals(LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE, status)
        assertTrue(status.isAuthorized)
    }

    @Test
    fun noGrantIsNotDetermined() {
        val status = locationAuthorizationStatus(fineGranted = false, coarseGranted = false)
        assertEquals(LocationAuthorizationStatus.NOT_DETERMINED, status)
        assertFalse(status.isAuthorized)
        assertFalse(status.hasBeenRequested)
    }

    @Test
    fun anAskedAndRefusedGrantIsDenied() {
        val status = locationAuthorizationStatus(
            fineGranted = false,
            coarseGranted = false,
            hasAsked = true,
        )
        assertEquals(LocationAuthorizationStatus.DENIED, status)
        assertTrue(status.isDenied)
        assertFalse(status.isAuthorized)
    }
}
