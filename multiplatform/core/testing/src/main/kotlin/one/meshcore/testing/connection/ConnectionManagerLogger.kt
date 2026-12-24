package one.meshcore.testing.connection

import kotlinx.coroutines.CoroutineScope
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.PersistentLogger

fun connectionManagerLogger(scope: CoroutineScope, recorded: MutableList<DebugLogEntryDto>) = PersistentLogger(
    scope,
    category = "ConnectionManager",
    record = { recorded += it },
)
