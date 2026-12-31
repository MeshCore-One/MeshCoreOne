package one.meshcore.cli

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CLICompletionEngineTest {
    private data class Case(
        val input: String,
        val isLocal: Boolean = false,
        val includeSession: Boolean = true,
        val exact: List<String>? = null,
        val contains: List<String> = emptyList(),
        val excludes: List<String> = emptyList(),
    )

    @Test
    fun staticCommandParameterAndValueCompletionsMatchSessionScope() {
        val engine = CLICompletionEngine()
        val cases = listOf(
            Case(
                "",
                isLocal = true,
                contains = listOf("help", "clear", "login", "session", "clock", "ver", "board", "reboot", "floodadv"),
                excludes = listOf("neighbors", "password", "setperm"),
            ),
            Case("", isLocal = false, excludes = listOf("floodadv")),
            Case(
                "",
                isLocal = false,
                includeSession = false,
                contains = listOf("help", "clear", "ver"),
                excludes = listOf("session", "logout"),
            ),
            Case("", isLocal = false, includeSession = true, contains = listOf("session", "logout")),
            Case("hel", isLocal = true, exact = listOf("help")),
            Case("session ", isLocal = true, contains = listOf("list", "local")),
            Case("v", isLocal = false, contains = listOf("ver")),
            Case("room", isLocal = false, excludes = listOf("room.post")),
            Case("room", isLocal = true, excludes = listOf("room.post")),
            Case("log", isLocal = false, contains = listOf("logout", "log"), excludes = listOf("login")),
            Case("log", isLocal = false, includeSession = false, contains = listOf("log"), excludes = listOf("logout")),
            Case("advert", isLocal = false, contains = listOf("advert", "advert.zerohop")),
            Case("disc", isLocal = false, contains = listOf("discover.neighbors")),
            Case("st", isLocal = false, contains = listOf("start")),
            Case("start ", isLocal = false, exact = listOf("ota")),
            Case("clock ", isLocal = true, contains = listOf("sync")),
            Case("clock ", isLocal = false, contains = listOf("sync")),
            Case("clear ", isLocal = false, contains = listOf("stats")),
            Case("log ", isLocal = false, contains = listOf("start", "stop", "erase")),
            Case("log st", isLocal = false, contains = listOf("start", "stop"), excludes = listOf("erase")),
            Case("powersaving ", isLocal = false, contains = listOf("on", "off")),
            Case("powersaving o", isLocal = false, contains = listOf("on", "off")),
            Case(
                "region ",
                isLocal = false,
                contains = listOf("list", "get", "put", "save", "default", "def"),
                excludes = listOf("load"),
            ),
            Case("region list ", isLocal = false, exact = listOf("allowed", "denied")),
            Case("region list a", isLocal = false, exact = listOf("allowed")),
            Case(
                "gps ",
                isLocal = false,
                contains = listOf(
                    "on", "off", "sync", "advert", "diag",
                    "period", "firstfix", "fix", "once", "fix_stats", "guard", "fence", "ref", "setloc",
                ),
            ),
            Case("gps advert ", isLocal = false, contains = listOf("none", "share", "prefs")),
            Case("gps advert s", isLocal = false, contains = listOf("share"), excludes = listOf("none", "prefs")),
            Case("gps advert sh", isLocal = false, contains = listOf("share")),
            Case("GPS ADVERT ", isLocal = false, contains = listOf("none", "prefs", "share")),
            Case(
                "get ",
                isLocal = false,
                contains = listOf(
                    "name", "radio", "flood.max", "bridge.enabled", "path.hash.mode", "loop.detect",
                    "bootloader.ver", "owner.info", "radio.rxgain", "bridge.channel", "pwrmgt.support",
                    "pwrmgt.source", "pwrmgt.bootreason", "pwrmgt.bootmv", "cad", "radio.fem.rxgain",
                    "extra.sf", "freq", "role",
                ),
                excludes = listOf("prv.key", "acl", "bat"),
            ),
            Case(
                "get ",
                isLocal = true,
                contains = listOf("bat", "name", "path.hash.mode", "custom"),
                excludes = listOf("role"),
            ),
            Case(
                "get pwrmgt.",
                isLocal = false,
                exact = listOf("pwrmgt.bootmv", "pwrmgt.bootreason", "pwrmgt.source", "pwrmgt.support"),
            ),
            Case("get prv", isLocal = false, excludes = listOf("prv.key")),
            Case("get a", isLocal = false, excludes = listOf("acl")),
            Case("set ", isLocal = false, contains = listOf("prv.key"), excludes = listOf("freq")),
            Case("set f", isLocal = false, excludes = listOf("freq")),
            Case(
                "set ",
                isLocal = true,
                contains = listOf("tx", "radio", "name", "multi.acks"),
                excludes = listOf("public.key", "bat"),
            ),
            Case("set loop.detect ", isLocal = false, exact = listOf("minimal", "moderate", "off", "strict")),
            Case("set loop.detect m", isLocal = false, exact = listOf("minimal", "moderate")),
            Case("set path.hash.mode ", isLocal = false, exact = listOf("0", "1", "2")),
            Case("set cad ", isLocal = false, exact = listOf("off", "on")),
            Case("set radio.fem.rxgain ", isLocal = false, exact = listOf("off", "on")),
            Case("set repeat ", isLocal = false, exact = listOf("off", "on")),
            Case("set allow.read.only ", isLocal = false, exact = listOf("off", "on")),
            Case("set bridge.enabled ", isLocal = false, exact = listOf("off", "on")),
            Case("set radio.rxgain ", isLocal = false, exact = listOf("off", "on")),
            Case("set multi.acks ", isLocal = false, exact = listOf("0", "1")),
            Case("set bridge.source ", isLocal = false, exact = listOf("rx", "tx")),
            Case("sen", isLocal = true, excludes = listOf("sensor")),
            Case("sen", isLocal = false, contains = listOf("sensor")),
            Case("sensor ", isLocal = false, exact = listOf("get", "list", "set")),
            Case("sensor ", isLocal = true, exact = emptyList()),
            Case("login ", isLocal = true, exact = emptyList()),
            Case("session list ", isLocal = true, exact = emptyList()),
            Case("get name ", isLocal = false, exact = emptyList()),
            Case("gps advert share ", isLocal = false, exact = emptyList()),
            Case("gps on ", isLocal = false, exact = emptyList()),
            Case("clear stats ", isLocal = false, exact = emptyList()),
            Case("log start ", isLocal = false, exact = emptyList()),
            Case("powersaving on ", isLocal = false, exact = emptyList()),
            Case("region load ", isLocal = false, exact = emptyList()),
            Case("clock sync ", isLocal = false, exact = emptyList()),
            Case("set loop.detect off ", isLocal = false, exact = emptyList()),
            Case("get loop.detect ", isLocal = false, exact = emptyList()),
            Case("start ota ", isLocal = false, exact = emptyList()),
            Case("region list allowed ", isLocal = false, exact = emptyList()),
            Case("region get ", isLocal = false, exact = emptyList()),
            Case("set repeat on ", isLocal = false, exact = emptyList()),
        )

        for (case in cases) {
            val actual = engine.completions(
                case.input,
                isLocal = case.isLocal,
                includeSessionCommands = case.includeSession,
            )
            case.exact?.let { expected ->
                if (case.input == "get pwrmgt.") {
                    assertEquals(expected.toSet(), actual.toSet(), case.input)
                    assertEquals(expected.size, actual.size, case.input)
                } else {
                    assertEquals(expected, actual, "${case.input} (local=${case.isLocal})")
                }
            }
            case.contains.forEach { assertContains(actual, it, "${case.input}: expected '$it'") }
            case.excludes.forEach { assertFalse(actual.contains(it), "${case.input}: unexpected '$it'") }
        }
    }

    @Test
    fun learnedNodeNamesAndCustomVarKeysReplaceFilterAndRespectArity() {
        val nodesEngine = CLICompletionEngine()
        assertTrue(nodesEngine.nodeNames.isEmpty())
        nodesEngine.updateNodeNames(listOf("Alpha", "Bravo", "Charlie"))
        assertEquals(listOf("Alpha", "Bravo", "Charlie"), nodesEngine.nodeNames)
        assertContains(nodesEngine.completions("login ", isLocal = true), "Bravo")
        assertEquals(listOf("Alpha"), nodesEngine.completions("login a", isLocal = true))

        nodesEngine.updateNodeNames(listOf("Delta", "Echo"))
        assertEquals(listOf("Delta", "Echo"), nodesEngine.nodeNames)

        nodesEngine.updateNodeNames(listOf("TestNode"))
        val sessionSuggestions = nodesEngine.completions("session ", isLocal = true)
        assertContains(sessionSuggestions, "list")
        assertContains(sessionSuggestions, "local")
        assertContains(sessionSuggestions, "TestNode")

        nodesEngine.updateNodeNames(listOf("MyRepeater"))
        assertContains(nodesEngine.completions("login my", isLocal = true), "MyRepeater")
        assertContains(nodesEngine.completions("login MyRep", isLocal = true), "MyRepeater")
        assertTrue(nodesEngine.completions("login MyRepeater ", isLocal = true).isEmpty())
        assertTrue(nodesEngine.completions("LOGIN MyRepeater ", isLocal = true).isEmpty())

        val varEngine = CLICompletionEngine()
        varEngine.updateCustomVarKeys(listOf("gps", "wifi_ssid"))
        val getSuggestions = varEngine.completions("get ", isLocal = true)
        assertContains(getSuggestions, "custom")
        assertContains(getSuggestions, "name")
        assertContains(getSuggestions, "gps")
        assertContains(getSuggestions, "wifi_ssid")
        assertEquals(getSuggestions.sorted(), getSuggestions)

        val setSuggestions = varEngine.completions("set ", isLocal = true)
        assertContains(setSuggestions, "name")
        assertContains(setSuggestions, "gps")
        assertFalse(setSuggestions.contains("custom"))
        assertTrue(varEngine.completions("get gps ", isLocal = true).isEmpty())
        assertTrue(varEngine.completions("set gps ", isLocal = true).isEmpty())

        varEngine.updateCustomVarKeys(listOf("WiFi_SSID", "gpsMode", "name"))
        assertEquals(listOf("WiFi_SSID"), varEngine.completions("get wifi", isLocal = true))
        assertEquals(listOf("WiFi_SSID"), varEngine.completions("set wifi", isLocal = true))
        assertEquals(listOf("name"), varEngine.completions("get name", isLocal = true))
        assertContains(varEngine.completions("get gp", isLocal = true), "gpsMode")

        varEngine.updateCustomVarKeys(listOf("c"))
        assertEquals(listOf("c"), varEngine.customVarKeys)
    }

    @Test
    fun firmware119GpsSensorAndCompanionRadioCompletionsMatchTargetScope() {
        val disabledLocal = CLICompletionEngine()
        assertFalse(disabledLocal.completions("", isLocal = true).contains("gps"))
        assertTrue(disabledLocal.completions("gps ", isLocal = true).isEmpty())

        val radioEngine = CLICompletionEngine().apply { radioCLIEnabled = true }
        val localGps = radioEngine.completions("gps ", isLocal = true)
        val remoteRadioGps = radioEngine.completions("gps ", isLocal = false, remoteTarget = CliRemoteTarget.RADIO)
        for (suggestions in listOf(localGps, remoteRadioGps)) {
            assertContains(suggestions, "period")
            assertContains(suggestions, "guard")
            assertContains(suggestions, "once")
            assertFalse(suggestions.contains("setloc"))
            assertFalse(suggestions.contains("advert"))
        }
        assertContains(radioEngine.completions("", isLocal = true), "gps")
        assertContains(radioEngine.completions("", isLocal = false, remoteTarget = CliRemoteTarget.RADIO), "gps")

        assertEquals(listOf("accept", "off", "on"), radioEngine.completions("gps guard ", isLocal = false))
        assertEquals(listOf("-s"), radioEngine.completions("gps once ", isLocal = false))
        assertTrue(radioEngine.completions("gps guard accept ", isLocal = false).isEmpty())
        assertTrue(radioEngine.completions("gps once -s ", isLocal = false).isEmpty())

        assertContains(
            radioEngine.completions("get ", isLocal = false, remoteTarget = CliRemoteTarget.REPEATER),
            "ro.password",
        )
        assertContains(radioEngine.completions("set ", isLocal = false), "ro.password")
        assertFalse(
            radioEngine.completions("get ", isLocal = false, remoteTarget = CliRemoteTarget.ROOM)
                .contains("ro.password"),
        )
        assertFalse(
            radioEngine.completions("set ", isLocal = false, remoteTarget = CliRemoteTarget.ROOM)
                .contains("ro.password"),
        )

        for (target in listOf(null, CliRemoteTarget.REPEATER, CliRemoteTarget.ROOM, CliRemoteTarget.SENSOR)) {
            assertContains(radioEngine.completions("get ", isLocal = false, remoteTarget = target), "advert.loc")
            assertEquals(
                listOf("none", "prefs", "share"),
                radioEngine.completions("set advert.loc ", isLocal = false, remoteTarget = target),
            )
        }

        val sensorGet = radioEngine.completions("get ", isLocal = false, remoteTarget = CliRemoteTarget.SENSOR)
        assertContains(sensorGet, "ro.password")
        assertContains(sensorGet, "guest.password")
        assertContains(sensorGet, "advert.loc")
        val sensorGps = radioEngine.completions("gps ", isLocal = false, remoteTarget = CliRemoteTarget.SENSOR)
        assertContains(sensorGps, "setloc")
        assertContains(sensorGps, "advert")
        assertContains(sensorGps, "period")
        assertContains(sensorGps, "guard")
        assertEquals(
            listOf("accept", "off", "on"),
            radioEngine.completions("gps guard ", isLocal = false, remoteTarget = CliRemoteTarget.SENSOR),
        )

        val localKeys = radioEngine.completions("get ", isLocal = true)
        val radioKeys = radioEngine.completions("get ", isLocal = false, remoteTarget = CliRemoteTarget.RADIO)
        for (keys in listOf(localKeys, radioKeys)) {
            assertContains(keys, "ble.name")
            assertContains(keys, "adc.multiplier")
            assertContains(keys, "buzzer")
            assertContains(keys, "ui.gps_action")
            assertContains(keys, "ui.show_clock")
        }
        assertEquals(listOf("off", "on"), radioEngine.completions("set buzzer ", isLocal = true))
        assertEquals(
            listOf("once", "toggle"),
            radioEngine.completions("set ui.gps_action ", isLocal = false, remoteTarget = CliRemoteTarget.RADIO),
        )
        assertEquals(listOf("0", "1"), radioEngine.completions("set ui.show_clock ", isLocal = true))
        assertEquals(listOf("0", "1"), radioEngine.completions("set wifi.enabled ", isLocal = true))
    }

    @Test
    fun roleAwareRemoteCompletionsExcludeWrongRoleVerbs() {
        val engine = CLICompletionEngine()

        val repeater = engine.completions("", isLocal = false, includeSessionCommands = false, CliRemoteTarget.REPEATER)
        assertContains(repeater, "discover.neighbors")
        assertContains(repeater, "region")
        assertFalse(repeater.contains("room.post"))
        assertEquals(repeater.distinct(), repeater)
        assertEquals(1, repeater.count { it == "clear" })

        val room = engine.completions("", isLocal = false, includeSessionCommands = false, CliRemoteTarget.ROOM)
        assertContains(room, "room.post")
        assertFalse(room.contains("discover.neighbors"))
        assertFalse(room.contains("neighbors"))
        assertFalse(room.contains("neighbor.remove"))
        assertEquals(room.distinct(), room)
        assertEquals(1, room.count { it == "clear" })
        assertFalse(engine.completions("set ", isLocal = false, remoteTarget = CliRemoteTarget.ROOM).contains("repeat"))

        val sensor = engine.completions("", isLocal = false, includeSessionCommands = false, CliRemoteTarget.SENSOR)
        assertFalse(sensor.contains("room.post"))
        assertFalse(sensor.contains("discover.neighbors"))
        assertFalse(sensor.contains("neighbors"))
        assertTrue(sensor.contains("region"))
        assertTrue(sensor.contains("io"))
        assertTrue(sensor.contains("poweroff"))
        assertTrue(sensor.contains("shutdown"))
    }

    @Test
    fun remoteSetCompletionsExcludeReadOnlyKeysWhileGetRetainsReadableKeys() {
        val engine = CLICompletionEngine()
        val readOnlyKeys = listOf(
            "acl",
            "public.key",
            "role",
            "bridge.type",
            "bootloader.ver",
            "pwrmgt.support",
            "pwrmgt.source",
            "pwrmgt.bootreason",
            "pwrmgt.bootmv",
        )
        val readableReadOnlyKeys = readOnlyKeys.drop(1)

        for (target in listOf(null, CliRemoteTarget.REPEATER, CliRemoteTarget.ROOM)) {
            val setKeys = engine.completions("set ", isLocal = false, remoteTarget = target)
            assertContains(setKeys, "name")
            assertContains(setKeys, "cad")
            assertContains(setKeys, "prv.key")
            for (key in readOnlyKeys) {
                assertFalse(setKeys.contains(key), "set completions for $target must exclude read-only key $key")
            }

            val getKeys = engine.completions("get ", isLocal = false, remoteTarget = target)
            assertFalse(getKeys.contains("acl"))
            for (key in readableReadOnlyKeys) {
                assertContains(getKeys, key, "get completions for $target must include readable key $key")
            }
        }
    }
}
