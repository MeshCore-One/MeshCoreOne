package one.meshcore.tools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestRustRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServiceToolsCliRemoteBridgeTest {
    @Test
    fun passwordOperationsStayScopedToRemoteAdminAndPreserveRoomMember() = runTest {
        val passwordStore = InMemoryNodePasswordStore()
        val roomKey = ByteArray(32) { 0x4A }
        val radioId = Uuid.random()
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        TestRustRuntime("mc1-tools-cli-bridge-", passwordStore = passwordStore).use { runtime ->
            val services = RustHostServices(
                host = runtime.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                nodePasswordStore = passwordStore,
            )
            try {
                val bridge = ServiceToolsCliRemoteBridge(
                    radioIdProvider = { radioId },
                    remoteNodeService = services.remoteNodeService,
                    nodeCliCoordinator = services.nodeCliCoordinator,
                    passwordStore = passwordStore,
                )

                passwordStore.storePassword(NodePasswordScope.ROOM_MEMBER, roomKey, "room-guest")
                assertNull(bridge.retrievePassword(roomKey))

                bridge.storePassword("admin-secret", roomKey)
                assertEquals("admin-secret", bridge.retrievePassword(roomKey))
                assertEquals(
                    "admin-secret",
                    passwordStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, roomKey),
                )
                assertEquals(
                    "room-guest",
                    passwordStore.retrievePassword(NodePasswordScope.ROOM_MEMBER, roomKey),
                )

                bridge.deletePassword(roomKey)
                assertNull(bridge.retrievePassword(roomKey))
                assertNull(passwordStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, roomKey))
                assertEquals(
                    "room-guest",
                    passwordStore.retrievePassword(NodePasswordScope.ROOM_MEMBER, roomKey),
                )
            } finally {
                services.close()
                serviceScope.cancel()
            }
        }
    }
}
