package one.meshcore.remotenode.ui

import one.meshcore.remotenode.NodeSettingsResponseParser
import one.meshcore.remotenode.PasswordApplyResult
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.SettingsApplyResult
import one.meshcore.remotenode.SyncTimeResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeSettingsBannerTest {
    @Test
    fun aDescribedFailureKeepsTheNodesOwnWords() {
        val banner = SyncTimeResult.Failed("clock not set").toBanner()

        assertEquals(ApplyBanner.FirmwareError("clock not set"), banner)
    }

    @Test
    fun anUndescribedFailureFallsBackToTheShippedSentence() {
        assertEquals(ApplyBanner.SyncTimeFailed, SyncTimeResult.Failed("").toBanner())
        assertEquals(ApplyBanner.SyncTimeFailed, SyncTimeResult.Failed("   ").toBanner())
    }

    @Test
    fun anUnexpectedReplyIsQuoted() {
        val banner = SyncTimeResult.Unexpected("WAT: 17").toBanner()

        assertEquals(ApplyBanner.UnexpectedResponse("WAT: 17"), banner)
    }

    @Test
    fun theParserCarriesTheReplyItCouldNotClassify() {
        val outcome = NodeSettingsResponseParser.classifyClockSyncResponse("WAT: 17")

        assertTrue(outcome is NodeSettingsResponseParser.ClockSyncOutcome.Unexpected)
        assertEquals("WAT: 17", outcome.response)
    }

    @Test
    fun everySyncOutcomeGetsItsOwnBanner() {
        val banners = listOf(
            SyncTimeResult.Synced,
            SyncTimeResult.ClockAhead,
            SyncTimeResult.Failed("a"),
            SyncTimeResult.Unexpected("b"),
            SyncTimeResult.TransportError(RemoteNodeError.Timeout),
        ).map { it.toBanner() }

        assertEquals(banners.size, banners.toSet().size)
    }

    @Test
    fun aRadioApplyNamesTheRadioInBothOutcomes() {
        assertEquals(ApplyBanner.RadioApplied, SettingsApplyResult.Applied.toRadioBanner())
        assertEquals(ApplyBanner.RadioApplyFailed, SettingsApplyResult.PartialFailure.toRadioBanner())
    }

    @Test
    fun everySuccessOutcomeIsTintedAsOne() {
        val successes = listOfNotNull(
            SettingsApplyResult.Applied.toBanner(),
            SettingsApplyResult.Applied.toRadioBanner(),
            SyncTimeResult.Synced.toBanner(),
            ApplyBanner.RebootSent,
            ApplyBanner.AdvertSent,
            ApplyBanner.RegionsSaved,
            ApplyBanner.PasswordChanged,
        )

        successes.forEach { assertTrue(isSuccessBanner(it), "$it reads as a failure") }
    }

    @Test
    fun aRefusalIsNotTintedAsASuccess() {
        val failures = listOfNotNull(
            SettingsApplyResult.PartialFailure.toRadioBanner(),
            SettingsApplyResult.PartialFailure.toBanner(),
            SyncTimeResult.Failed("clock not set").toBanner(),
            ApplyBanner.NoService,
        )

        failures.forEach { assertFalse(isSuccessBanner(it), "$it reads as a success") }
    }

    @Test
    fun theOtherRadioOutcomesKeepTheirGeneralMeaning() {
        assertNull(SettingsApplyResult.InvalidFields.toRadioBanner())
        assertEquals(ApplyBanner.NotLoaded, SettingsApplyResult.NotLoaded.toRadioBanner())
        assertEquals(
            ApplyBanner.TransportError("Request timed out", RemoteNodeError.Timeout),
            SettingsApplyResult.TransportError(RemoteNodeError.Timeout).toRadioBanner(),
        )
    }

    @Test
    fun anAppliedSectionFlashesInsteadOfASuccessBanner() {
        assertEquals(ApplyBanner.Success, SettingsApplyResult.Applied.toBanner())
        assertNull(SettingsApplyResult.Applied.bannerUnlessApplied())
        assertEquals(ApplyBanner.PartialFailure, SettingsApplyResult.PartialFailure.bannerUnlessApplied())
        assertNull(SettingsApplyResult.InvalidFields.bannerUnlessApplied())
        assertEquals(ApplyBanner.NotLoaded, SettingsApplyResult.NotLoaded.bannerUnlessApplied())
    }

    @Test
    fun aLocalValidationRefusalHasNoBanner() {
        assertNull(SettingsApplyResult.InvalidFields.toBanner())
        assertNull(SettingsApplyResult.InvalidFields.toRadioBanner())
    }

    @Test
    fun aTransportFailureKeepsTheErrorDescription() {
        assertEquals(
            ApplyBanner.TransportError("Permission denied", RemoteNodeError.PermissionDenied),
            SettingsApplyResult.TransportError(RemoteNodeError.PermissionDenied).toBanner(),
        )
        assertEquals(
            ApplyBanner.TransportError("Radio contact list is full", RemoteNodeError.RadioContactsFull),
            SettingsApplyResult.TransportError(RemoteNodeError.RadioContactsFull).toBanner(),
        )
    }

    @Test
    fun aPasswordRefusalNamesTheRefusal() {
        assertNull(PasswordApplyResult.Applied.toBanner())
        assertEquals(ApplyBanner.PasswordEmpty, PasswordApplyResult.Empty.toBanner())
        assertEquals(ApplyBanner.PasswordMismatch, PasswordApplyResult.Mismatch.toBanner())
        assertEquals(ApplyBanner.PasswordFailed, PasswordApplyResult.Failed.toBanner())
        assertEquals(
            ApplyBanner.TransportError("Request timed out", RemoteNodeError.Timeout),
            PasswordApplyResult.TransportError(RemoteNodeError.Timeout).toBanner(),
        )
    }
}
