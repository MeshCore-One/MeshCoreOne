package one.meshcore.tools.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.tools.NodeDiscoveryResult
import one.meshcore.tools.NodeDiscoveryViewModel
import one.meshcore.tools.NodeDiscoveryWorkspace

internal data class NodeDiscoveryActions(
    val scan: () -> Unit,
    val stop: () -> Unit,
    val add: (NodeDiscoveryResult) -> Unit,
)

internal fun nodeDiscoveryActions(
    scope: CoroutineScope,
    model: NodeDiscoveryViewModel,
    workspace: NodeDiscoveryWorkspace?,
    onLocalAddSuccess: () -> Unit,
): NodeDiscoveryActions = if (workspace != null) {
    NodeDiscoveryActions(workspace::scan, workspace::stopScan, workspace::addNode)
} else {
    NodeDiscoveryActions(
        scan = { model.scan(scope) },
        stop = { model.stopScan() },
        add = { row ->
            scope.launch {
                model.addNode(row)
                if (model.state.value.isAdded(row)) onLocalAddSuccess()
            }
        },
    )
}

internal enum class NodeDiscoveryScanHaptic {
    TAP,
    SUCCESS,
    WARNING,
}

internal fun nodeDiscoveryScanHaptic(
    wasScanning: Boolean,
    isScanning: Boolean,
    hasResults: Boolean,
): NodeDiscoveryScanHaptic? = when {
    !wasScanning && isScanning -> NodeDiscoveryScanHaptic.TAP
    wasScanning && !isScanning && hasResults -> NodeDiscoveryScanHaptic.SUCCESS
    wasScanning && !isScanning -> NodeDiscoveryScanHaptic.WARNING
    else -> null
}
