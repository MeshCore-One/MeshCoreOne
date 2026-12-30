package one.meshcore.remotenode

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepeaterSettingsControllerTest {
    private class FakeRegionState(
        var fetchedRegions: List<RepeaterRegionEntry> = listOf(
            RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
        ),
        var defaultScope: RegionDefaultScope = RegionDefaultScope.Cleared,
        var savedToFlash: Boolean = false,
        var onPut: ((String, String?) -> RegionMutationResult)? = null,
        var onRemove: ((String, Boolean) -> RegionRemoveResult)? = null,
        var onSetFlood: ((String, Boolean) -> RegionMutationResult)? = null,
        var onSetDefaultScope: ((String?) -> RegionDefaultScope)? = null,
        var onSave: (() -> RegionMutationResult)? = null,
    ) {
        val calls = mutableListOf<String>()

        fun actions() = RepeaterRegionActions(
            fetchRegions = {
                calls += "fetchRegions"
                fetchedRegions
            },
            fetchDefaultScope = {
                calls += "fetchDefaultScope"
                defaultScope
            },
            setRegionFlood = { name, allow ->
                calls += "setFlood:$name:$allow"
                onSetFlood?.invoke(name, allow) ?: RegionMutationResult(savedToFlash)
            },
            setDefaultScope = { name ->
                calls += "setDefaultScope:$name"
                onSetDefaultScope?.invoke(name) ?: name?.let(RegionDefaultScope::Named) ?: RegionDefaultScope.Cleared
            },
            putRegion = { name, parent ->
                calls += "put:$name:$parent"
                onPut?.invoke(name, parent) ?: RegionMutationResult(savedToFlash)
            },
            removeRegion = { name, clearDefault ->
                calls += "remove:$name:$clearDefault"
                onRemove?.invoke(name, clearDefault) ?: RegionRemoveResult.Removed(savedToFlash)
            },
            saveRegions = {
                calls += "save"
                onSave?.invoke() ?: RegionMutationResult(savedToFlash = true)
            },
        )
    }

    private fun controller(
        sender: ScriptedCliSender,
        regionState: FakeRegionState = FakeRegionState(),
    ): RepeaterSettingsController {
        val helper = NodeSettingsController(
            sender.send,
            sender.send,
            NodeAdminActions(
                fetchClock = { RemoteClockReading("00:00 - 1/1/2026 UTC", 0L) },
                syncClock = { RemoteClockSyncOutcome.Synced(null) },
                forceAdvert = { RemoteAdvertOutcome.Sent },
                changeAdminPassword = {},
                reboot = {},
            ),
        )
        return RepeaterSettingsController(helper, sender.send, regionState.actions())
    }

    private suspend fun loaded(
        regionState: FakeRegionState = FakeRegionState(),
        firmwareVersion: String? = "v1.15.0",
    ): RepeaterSettingsController {
        val controller = controller(ScriptedCliSender(), regionState)
        firmwareVersion?.let { controller.helper.setNodeInfo(it, null, null) }
        controller.fetchRegions()
        return controller
    }

    @Test
    fun fetchBehaviorStoresValues() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get repeat" -> "on"
                    "get advert.interval" -> "120"
                    "get flood.advert.interval" -> "24"
                    "get flood.max" -> "8"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchBehaviorSettings()

        assertEquals(true, controller.repeaterEnabled)
        assertEquals(120, controller.advertIntervalMinutes)
        assertEquals(24, controller.floodAdvertIntervalHours)
        assertEquals(8, controller.floodMaxHops)
        assertTrue(controller.behaviorLoaded)
        assertFalse(controller.behaviorSettingsModified)
    }

    @Test
    fun applyBehaviorSendsOnlyChangedFields() = runTest {
        val sender = ScriptedCliSender().apply {
            respond = { cmd ->
                when (cmd) {
                    "get repeat" -> "on"
                    "get advert.interval" -> "120"
                    "get flood.advert.interval" -> "24"
                    "get flood.max" -> "8"
                    else -> "OK"
                }
            }
        }
        val controller = controller(sender)
        controller.fetchBehaviorSettings()
        sender.sent.clear()

        controller.repeaterEnabled = false
        controller.floodMaxHops = 10
        val result = controller.applyBehaviorSettings()

        assertIs<SettingsApplyResult.Applied>(result)
        assertContentEquals(listOf("set repeat off", "set flood.max 10"), sender.setCommands)
    }

    @Test
    fun applyBehaviorValidationFailureSendsNothing() = runTest {
        val sender = ScriptedCliSender()
        val controller = controller(sender)
        controller.advertIntervalMinutes = 30
        val result = controller.applyBehaviorSettings()
        assertIs<SettingsApplyResult.InvalidFields>(result)
        assertTrue(controller.behaviorValidation!!.advertIntervalInvalid)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun fetchRegionsStoresTypedTree() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("eu", "*", 1, floodAllowed = false, isHome = true),
            ),
        )
        val controller = controller(ScriptedCliSender(), state)
        controller.fetchRegions()
        assertEquals(listOf("*", "eu"), controller.regions.map { it.name })
        assertEquals("*", controller.regions[1].parentName)
        assertTrue(controller.regionsLoaded)
    }

    @Test
    fun fetchRegionsDoesNotMarkLoadedOnEmptyResult() = runTest {
        val state = FakeRegionState(fetchedRegions = emptyList())
        val controller = controller(ScriptedCliSender(), state)
        controller.fetchRegions()
        assertFalse(controller.regionsLoaded)
        assertTrue(controller.regionsError)
    }

    @Test
    fun addRegionSendsNothingWhenNotLoaded() = runTest {
        val state = FakeRegionState()
        val controller = controller(ScriptedCliSender(), state)
        assertIs<RegionOpResult.NotLoaded>(controller.addRegion("Europe"))
        assertTrue(state.calls.isEmpty())
    }

    @Test
    fun addRegionIsFloodAllowedUnderUnscoped() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)

        assertIs<RegionOpResult.Applied>(controller.addRegion("Europe"))
        val added = controller.regions.last()
        assertEquals("Europe", added.name)
        assertEquals("*", added.parentName)
        assertEquals(1, added.depth)
        assertTrue(added.floodAllowed)
        assertTrue(controller.hasUnsavedRegionChanges)
        assertEquals("put:Europe:null", state.calls.last())
        assertIs<RegionOpResult.AddValidationFailed>(controller.addRegion("Europe"))
    }

    @Test
    fun addRegionWithNamedParentPassesParentName() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        controller.replaceRegions(
            listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false),
            ),
        )

        assertIs<RegionOpResult.Applied>(controller.addRegion("gta", RepeaterRegionEntry.Parent.Named("on")))
        assertEquals("put:gta:on", state.calls.last())
        assertEquals("on", controller.regions.last().parentName)
        assertEquals(2, controller.regions.last().depth)
        assertTrue(controller.regions.last().floodAllowed)
    }

    @Test
    fun addRegionNamedWildcardPassesNullParent() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        assertIs<RegionOpResult.Applied>(
            controller.addRegion("Europe", RepeaterRegionEntry.Parent.Named(WILDCARD_REGION_NAME)),
        )
        assertEquals("put:Europe:null", state.calls.last())
        assertEquals(WILDCARD_REGION_NAME, controller.regions.last().parentName)
    }

    @Test
    fun addRegionNamedParentMissingDoesNotSend() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        state.calls.clear()

        assertIs<RegionOpResult.AddValidationFailed>(
            controller.addRegion("gta", RepeaterRegionEntry.Parent.Named("nope")),
        )
        assertTrue(state.calls.isEmpty())
        assertFalse(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun addRegionInsertsAfterGrandchildren() = runTest {
        val controller = loaded()
        controller.replaceRegions(
            listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("gta", "on", 2, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("downtown", "gta", 3, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("can", "*", 1, floodAllowed = true, isHome = false),
            ),
        )

        assertIs<RegionOpResult.Applied>(controller.addRegion("ottawa", RepeaterRegionEntry.Parent.Named("on")))
        assertEquals(listOf("*", "on", "gta", "downtown", "ottawa", "can"), controller.regions.map { it.name })
    }

    @Test
    fun addRegionUsesLiveParentDepthAfterPutReply() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        controller.replaceRegions(
            listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false),
            ),
        )
        state.onPut = { _, _ ->
            controller.replaceRegions(
                listOf(
                    RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                    RepeaterRegionEntry("can", "*", 1, floodAllowed = true, isHome = false),
                    RepeaterRegionEntry("on", "can", 2, floodAllowed = true, isHome = false),
                ),
            )
            RegionMutationResult(savedToFlash = false)
        }

        assertIs<RegionOpResult.Applied>(controller.addRegion("gta", RepeaterRegionEntry.Parent.Named("on")))
        assertEquals("gta", controller.regions.last().name)
        assertEquals("on", controller.regions.last().parentName)
        assertEquals(3, controller.regions.last().depth)
    }

    @Test
    fun addRegionEmptyNameDoesNotSend() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        state.calls.clear()
        assertIs<RegionOpResult.EmptyName>(controller.addRegion("   "))
        assertTrue(state.calls.isEmpty())
        assertEquals(listOf("*"), controller.regions.map { it.name })
    }

    @Test
    fun toggleFloodUpdatesEntry() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        controller.addRegion("us")
        val result = controller.toggleRegionFlood("us")
        assertIs<RegionOpResult.Applied>(result)
        assertFalse(controller.regions.single { it.name == "us" }.floodAllowed)
        assertEquals("setFlood:us:false", state.calls.last())
    }

    @Test
    fun toggleRegionFloodSendsNothingWhenNotLoaded() = runTest {
        val state = FakeRegionState()
        val controller = controller(ScriptedCliSender(), state)
        controller.replaceRegions(
            listOf(RepeaterRegionEntry("us", "*", 1, floodAllowed = true, isHome = false)),
        )
        assertIs<RegionOpResult.NotLoaded>(controller.toggleRegionFlood("us"))
        assertTrue(state.calls.isEmpty())
    }

    @Test
    fun setDefaultScopeUpdatesNameAndMarksFloodAllowed() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = false, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Cleared,
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        state.calls.clear()

        assertIs<RegionOpResult.Applied>(controller.setDefaultScope("duckburg"))
        assertEquals(listOf("setDefaultScope:duckburg"), state.calls)
        assertEquals("duckburg", controller.defaultScopeName)
        assertTrue(controller.regions.single { it.name == "duckburg" }.floodAllowed)
        assertFalse(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun setDefaultScopeClearsWhenNullPassed() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Named("duckburg"),
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        state.calls.clear()

        assertIs<RegionOpResult.Applied>(controller.setDefaultScope(null))
        assertEquals(listOf("setDefaultScope:null"), state.calls)
        assertNull(controller.defaultScopeName)
    }

    @Test
    fun setDefaultScopeDoesNotSendWildcardOrSameValue() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Named("duckburg"),
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        state.calls.clear()

        assertIs<RegionOpResult.Applied>(controller.setDefaultScope(WILDCARD_REGION_NAME))
        assertIs<RegionOpResult.Applied>(controller.setDefaultScope("duckburg"))
        assertTrue(state.calls.isEmpty())
        assertEquals("duckburg", controller.defaultScopeName)
    }

    @Test
    fun fetchDefaultScopeTreatsClearedAsNull() = runTest {
        val state = FakeRegionState(defaultScope = RegionDefaultScope.Cleared)
        val controller = loaded(state)
        controller.fetchDefaultScope()
        assertTrue(controller.defaultScopeLoaded)
        assertNull(controller.defaultScopeName)
    }

    @Test
    fun removeRegionOfCurrentDefaultRequestsClearAndUpdatesState() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Named("duckburg"),
            onRemove = { _, _ -> RegionRemoveResult.Removed(savedToFlash = false) },
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        state.calls.clear()

        assertIs<RegionOpResult.Applied>(controller.removeRegion("duckburg"))
        assertEquals(listOf("remove:duckburg:false", "setDefaultScope:null"), state.calls)
        assertEquals(listOf("*"), controller.regions.map { it.name })
        assertNull(controller.defaultScopeName)
        assertFalse(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun removeRegionOfCurrentDefaultKeepsNameWhenClearFails() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Named("duckburg"),
            onRemove = { _, _ -> RegionRemoveResult.Removed(savedToFlash = false) },
            onSetDefaultScope = { throw RemoteNodeError.RadioCliRejected("save failed") },
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        state.calls.clear()

        assertIs<RegionOpResult.UnknownRegion>(controller.removeRegion("duckburg"))
        assertEquals(listOf("*"), controller.regions.map { it.name })
        assertEquals("duckburg", controller.defaultScopeName)
        assertTrue(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun removeRegionReportsNotEmptyAndUnknownRegion() = runTest {
        val state = FakeRegionState(
            onRemove = { name, _ ->
                if (name == "us") RegionRemoveResult.NotEmpty else RegionRemoveResult.UnknownRegion
            },
        )
        val controller = loaded(state)
        assertIs<RegionOpResult.NotEmpty>(controller.removeRegion("us"))
        assertIs<RegionOpResult.UnknownRegion>(controller.removeRegion("missing"))
    }

    @Test
    fun saveRegionsAfterEmptyRefetchStillPersists() = runTest {
        val state = FakeRegionState()
        val controller = loaded(state)
        controller.addRegion("Europe")
        assertTrue(controller.hasUnsavedRegionChanges)

        state.fetchedRegions = emptyList()
        controller.fetchRegions()
        assertFalse(controller.regionsLoaded)
        assertTrue(controller.regionsError)
        assertTrue(controller.hasUnsavedRegionChanges)
        assertTrue(controller.regions.map { it.name }.contains("Europe"))

        state.calls.clear()
        assertIs<RegionOpResult.Applied>(controller.saveRegions())
        assertEquals(listOf("save"), state.calls)
        assertFalse(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun saveRegionsClearsUnsavedFlag() = runTest {
        val controller = loaded()
        controller.addRegion("us")
        assertTrue(controller.hasUnsavedRegionChanges)
        assertIs<RegionOpResult.Applied>(controller.saveRegions())
        assertFalse(controller.hasUnsavedRegionChanges)
    }

    @Test
    fun fetchDefaultScopeSendsNothingBeforeV115() = runTest {
        val state = FakeRegionState(defaultScope = RegionDefaultScope.Named("duckburg"))
        val controller = loaded(state, firmwareVersion = "v1.14.1")
        state.calls.clear()

        controller.fetchDefaultScope()

        assertTrue(state.calls.isEmpty())
        assertFalse(controller.supportsRegionDefaultScope)
        assertFalse(controller.defaultScopeLoaded)
        assertNull(controller.defaultScopeName)
    }

    @Test
    fun fetchDefaultScopeSendsForCliVerBannerAtV115() = runTest {
        val state = FakeRegionState(defaultScope = RegionDefaultScope.Named("duckburg"))
        val controller = loaded(state, firmwareVersion = "MeshCore v1.15.0 (2025-04-18)")
        state.calls.clear()

        controller.fetchDefaultScope()

        assertEquals(listOf("fetchDefaultScope"), state.calls)
        assertTrue(controller.supportsRegionDefaultScope)
        assertTrue(controller.defaultScopeLoaded)
        assertEquals("duckburg", controller.defaultScopeName)
    }

    @Test
    fun fetchDefaultScopeSendsNothingWhenFirmwareIsUnknown() = runTest {
        val state = FakeRegionState(defaultScope = RegionDefaultScope.Named("duckburg"))
        val controller = loaded(state, firmwareVersion = null)
        state.calls.clear()

        controller.fetchDefaultScope()

        assertTrue(state.calls.isEmpty())
        assertFalse(controller.supportsRegionDefaultScope)
        assertFalse(controller.defaultScopeLoaded)
    }

    @Test
    fun setDefaultScopeSendsNothingBeforeV115() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
        )
        val controller = loaded(state, firmwareVersion = "v1.14.1")
        state.calls.clear()

        assertIs<RegionOpResult.NotLoaded>(controller.setDefaultScope("duckburg"))
        assertTrue(state.calls.isEmpty())
        assertNull(controller.defaultScopeName)
    }

    @Test
    fun removeRegionOfCurrentDefaultSkipsClearBeforeV115() = runTest {
        val state = FakeRegionState(
            fetchedRegions = listOf(
                RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
                RepeaterRegionEntry("duckburg", "*", 1, floodAllowed = true, isHome = false),
            ),
            defaultScope = RegionDefaultScope.Named("duckburg"),
        )
        val controller = loaded(state)
        controller.fetchDefaultScope()
        controller.helper.setNodeInfo("v1.14.1", null, null)
        state.calls.clear()

        assertIs<RegionOpResult.Applied>(controller.removeRegion("duckburg"))
        assertEquals(listOf("remove:duckburg:false"), state.calls)
        assertEquals("duckburg", controller.defaultScopeName)
    }
}
