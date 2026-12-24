package one.meshcore.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.ui.icons.AppIcons

@Composable
fun PossibleMatchMarker(modifier: Modifier = Modifier) {
    var showingExplanation by remember { mutableStateOf(false) }
    val label = stringResource(R.string.remotenodes_remote_nodes_status_possible_match)
    val hint = stringResource(possibleMatchMarkerHintRes())

    IconButton(
        onClick = { showingExplanation = true },
        modifier = modifier.semantics { stateDescription = hint },
    ) {
        Icon(
            painter = painterResource(POSSIBLE_MATCH_ICON),
            contentDescription = label,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(POSSIBLE_MATCH_ICON_DP.dp),
        )
    }

    if (showingExplanation) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.remotenodes_remote_nodes_status_possible_match_title),
            message = stringResource(R.string.remotenodes_remote_nodes_status_possible_match_explanation),
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = { showingExplanation = false },
        )
    }
}

fun possibleMatchMarkerHintRes() = R.string.remotenodes_remote_nodes_status_possible_match_explanation

val POSSIBLE_MATCH_ICON get() = AppIcons.Info

const val POSSIBLE_MATCH_BUTTON_DP = 48
const val POSSIBLE_MATCH_ICON_DP = 16
