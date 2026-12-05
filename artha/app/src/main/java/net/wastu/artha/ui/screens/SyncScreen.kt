package net.wastu.artha.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import net.wastu.artha.ArthaApplication
import net.wastu.artha.ui.components.PageScaffold

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SyncScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ArthaApplication
    val status by app.cloudSync.status.collectAsStateWithLifecycle()
    // Not saved across process death: a pasted device link carries the sync key.
    val address = remember { TextFieldState() }
    val colors = MaterialTheme.colorScheme
    val on = status.url != null
    LaunchedEffect(on) { if (on) address.clearText() }

    PageScaffold(title = "Sync", onBack = onBack) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
            val title = when {
                status.syncing -> "Syncing"
                !on -> "Sync is off"
                status.error != null -> "Couldn’t sync"
                else -> "Sync is on"
            }
            val support = status.error
                ?: if (!on) "Keeps your devices in step through your own Cloudflare Worker"
                else status.lastSyncedAt?.let { "Last synced ${formatRelativeTime(it)}" } ?: "Not synced yet"
            ListItem(
                headlineContent = { Text(title, style = MaterialTheme.typography.titleLarge) },
                supportingContent = { Text(support, color = if (status.error != null) colors.error else colors.onSurfaceVariant) },
                modifier = Modifier.padding(top = 8.dp),
            )
            if (status.syncing) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            else HorizontalDivider(Modifier.padding(horizontal = 16.dp))

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!on) {
                    OutlinedTextField(
                        state = address,
                        label = { Text("Worker address or device link") },
                        labelPosition = TextFieldLabelPosition.Above(),
                        placeholder = { Text("artha-sync.you.workers.dev") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        lineLimits = TextFieldLineLimits.SingleLine, enabled = !status.syncing,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !status.syncing && address.text.isNotBlank(),
                        onClick = {
                            val input = address.text.toString()
                            app.applicationScope.launch { app.cloudSync.connect(input) }
                        },
                    ) { Text("Turn on") }
                    Text(
                        "Payments, notes and categories are encrypted on this phone before they leave it. " +
                            "On your first device enter the Worker’s address. On the others paste its device link.",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    )
                } else {
                    Text(
                        status.url.orEmpty().removePrefix("https://"),
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !status.syncing, onClick = { app.syncCloud() }) { Text("Sync now") }
                        OutlinedButton(onClick = { copyDeviceLink(context, app.cloudSync.deviceLink()) }) { Text("Copy device link") }
                    }
                    Text(
                        "Anyone with the device link can read and change your synced data. Keep a copy somewhere safe: " +
                            "it is the only way to add a device.",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    )
                    TextButton(enabled = !status.syncing, onClick = { app.applicationScope.launch { app.cloudSync.disconnect() } }) {
                        Text("Turn off")
                    }
                }
            }
        }
    }
}

private fun copyDeviceLink(context: Context, link: String?) {
    if (link == null) {
        Toast.makeText(context, "The sync key cannot be read", Toast.LENGTH_SHORT).show()
        return
    }
    val clip = ClipData.newPlainText("Artha device link", link)
    // Keeps the key out of the clipboard preview.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
    Toast.makeText(context, "Device link copied", Toast.LENGTH_SHORT).show()
}
