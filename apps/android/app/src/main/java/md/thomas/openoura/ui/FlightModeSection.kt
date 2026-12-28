package md.thomas.openoura.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import md.thomas.openoura.ble.RingFlightMode

/** Ring flight mode: turn it on now, or after every completed sync. */
@Composable
fun FlightModeSection(syncing: Boolean) {
    val colors = Obs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<RingFlightMode.Result?>(null) }
    var afterSync by remember { mutableStateOf(RingFlightMode.afterSync(context)) }

    Rule("flight mode")
    ActionRow(if (sending) "Turning on…" else "Turn on flight mode") {
        if (sending || syncing) return@ActionRow
        sending = true
        result = null
        scope.launch {
            try {
                result = RingFlightMode.turnOn(context)
            } finally {
                sending = false
            }
        }
    }
    result?.let {
        Text(it.line, fontFamily = Obs.prose, fontSize = 13.sp, color = if (it.ok) colors.ink2 else colors.bad)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Turn on after every sync",
            modifier = Modifier.weight(1f),
            fontFamily = Obs.prose,
            fontSize = 14.sp,
            color = colors.ink,
        )
        Segmented(
            options = listOf("off", "on"),
            selectedIndex = if (afterSync) 1 else 0,
            onSelect = {
                afterSync = it == 1
                RingFlightMode.setAfterSync(context, afterSync)
            },
        )
    }
    Text(
        "The ring keeps measuring with its radio off, for up to 7 days. Put it on the charger " +
            "to turn flight mode off.",
        fontFamily = Obs.prose,
        fontSize = 12.sp,
        color = colors.muted,
    )
}
