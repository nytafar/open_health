package md.thomas.openoura.serversync

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.WorkInfo
import md.thomas.openoura.ui.ActionRow
import md.thomas.openoura.ui.Obs
import md.thomas.openoura.ui.Rule
import java.text.DateFormat
import java.util.Date

/** The "your server" part of the sync screen: address, token, state and "Send now". */
@Composable
internal fun ServerSyncSection() {
    val context = LocalContext.current
    val colors = Obs.colors
    val settings = remember { ServerSyncSettings(context) }
    var url by remember { mutableStateOf(settings.url.orEmpty()) }
    var token by remember { mutableStateOf("") }
    var configured by remember { mutableStateOf(settings.isConfigured) }
    var note by remember { mutableStateOf<String?>(null) }
    val work by remember { ServerSync.observe(context) }.collectAsState(initial = emptyList())
    val state = work.firstOrNull()?.state

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Rule("your server")
        Body(
            "Optional. After each ring sync the app sends the raw records to a server you run. " +
                "The phone keeps its full copy, and the ring key is never sent.",
        )
        Field(url, "https://…", KeyboardType.Uri) { url = it }
        Field(
            token,
            if (configured) "token saved — type to replace it" else "token",
            KeyboardType.Password,
            PasswordVisualTransformation(),
        ) { token = it }

        ActionRow("Save and send") {
            val address = normalizeServerUrl(url)
            // A saved token belongs to its own server; a new address needs one typed in.
            val saved = if (address == settings.url) settings.token.orEmpty() else ""
            val secret = token.trim().ifEmpty { saved }
            note = when {
                address == null -> "The address must start with https://"
                secret.isEmpty() -> "Enter the token from the server."
                else -> {
                    settings.save(address, secret)
                    url = address
                    token = ""
                    configured = true
                    ServerSync.enqueue(context)
                    null
                }
            }
        }
        if (configured) {
            ActionRow("Turn off server sync") {
                ServerSync.cancel(context)
                settings.clear()
                url = ""
                token = ""
                configured = false
                note = null
            }
        }

        val problem = note ?: if (configured && state != WorkInfo.State.RUNNING) settings.problem else null
        problem?.let { Text(it, fontFamily = Obs.prose, fontSize = 13.sp, color = colors.bad) }
        if (configured) Body(statusLine(state, settings.lastSuccessMs))
    }
}

private fun statusLine(state: WorkInfo.State?, lastSuccessMs: Long?): String {
    val last = lastSuccessMs?.let {
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
        "The server had every record at $time."
    } ?: "Nothing confirmed by the server yet."
    return when (state) {
        WorkInfo.State.RUNNING -> "Sending… $last"
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "Waiting to send. $last"
        else -> last
    }
}

@Composable
private fun Body(text: String) {
    Text(text, fontFamily = Obs.prose, fontSize = 12.sp, color = Obs.colors.muted)
}

@Composable
private fun Field(
    value: String,
    placeholder: String,
    keyboard: KeyboardType,
    transformation: VisualTransformation = VisualTransformation.None,
    onChange: (String) -> Unit,
) {
    val colors = Obs.colors
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        visualTransformation = transformation,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboard),
        textStyle = TextStyle(fontFamily = Obs.prose, fontSize = 14.sp, color = colors.ink),
        cursorBrush = SolidColor(colors.ink),
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.rule.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp),
        decorationBox = { field ->
            if (value.isEmpty()) {
                Text(placeholder, fontFamily = Obs.prose, fontSize = 14.sp, color = colors.muted)
            }
            field()
        },
    )
}
