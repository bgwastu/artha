package net.wastu.artha.ui.screens

import android.content.ClipData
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import net.wastu.artha.ArthaApplication
import net.wastu.artha.data.cloud.LinkedDevice
import net.wastu.artha.data.cloud.Pairing
import net.wastu.artha.data.cloud.ScannedCode
import net.wastu.artha.data.cloud.workerHost
import net.wastu.artha.ui.components.PageScaffold
import net.wastu.artha.ui.components.QrCode
import net.wastu.artha.ui.components.QrScanner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SyncScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ArthaApplication
    val sync = app.cloudSync
    val status by sync.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val address = remember { TextFieldState() }
    val colors = MaterialTheme.colorScheme
    val on = status.url != null
    val pairing = status.pairing
    LaunchedEffect(on) { if (on) address.clearText() }
    // Polls only while the code is on screen.
    LaunchedEffect(pairing?.url, pairing?.expired) { if (pairing != null && !pairing.expired) sync.awaitLink() }

    var scanning by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<ScannedCode?>(null) }
    var devices by remember { mutableStateOf<List<LinkedDevice>?>(null) }
    var devicesError by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var mcpLink by remember { mutableStateOf<String?>(null) }
    var mcpError by remember { mutableStateOf<String?>(null) }
    var mcpBusy by remember { mutableStateOf(true) }
    LaunchedEffect(on, reload) {
        if (!on) return@LaunchedEffect
        runCatching { sync.devices() }
            .onSuccess { devices = it; devicesError = null }
            .onFailure { devicesError = it.message }
        runCatching { sync.mcpLink() }
            .onSuccess { mcpLink = it; mcpError = null; mcpBusy = false }
            .onFailure { mcpError = it.message }
    }
    fun toast(message: String?) = Toast.makeText(context, message ?: "Something went wrong", Toast.LENGTH_LONG).show()

    PageScaffold(title = "Sync", onBack = onBack) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
            val title = when {
                status.syncing -> "Syncing"
                pairing != null -> "Link this phone"
                !on -> "Sync is off"
                status.error != null -> "Couldn’t sync"
                else -> "Sync is on"
            }
            val support = status.error
                ?: when {
                    pairing != null -> "Scan with “Link a device” on a phone that syncs"
                    !on -> "Encrypted, through your own Cloudflare Worker"
                    else -> status.lastSyncedAt?.let { "Last synced ${formatRelativeTime(it)}" } ?: "Not synced yet"
                }
            ListItem(
                headlineContent = { Text(title, style = MaterialTheme.typography.titleLarge) },
                supportingContent = { Text(support, color = if (status.error != null) colors.error else colors.onSurfaceVariant) },
                modifier = Modifier.padding(top = 8.dp),
            )
            if (status.syncing) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            else HorizontalDivider(Modifier.padding(horizontal = 16.dp))

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    pairing != null -> LinkThisPhone(pairing, onNewCode = sync::newCode, onCancel = sync::cancelLink)
                    !on -> {
                        OutlinedTextField(
                            state = address,
                            label = { Text("Worker address") },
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
                                app.applicationScope.launch { sync.connect(input) }
                            },
                        ) { Text("Turn on") }
                    }
                    else -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !status.syncing, onClick = { app.syncCloud() }) { Text("Sync now") }
                            OutlinedButton(onClick = { scanning = true }) {
                                Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                                Text("Link a device")
                            }
                        }
                        Text(
                            "On the web: open ${workerHost(status.url.orEmpty())}",
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        )
                    }
                }
            }

            if (on && pairing == null) {
                Text(
                    "Linked devices", style = MaterialTheme.typography.titleMedium, color = colors.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                )
                devicesError?.let { Text(it, color = colors.error, modifier = Modifier.padding(16.dp)) }
                devices?.forEach { device ->
                    DeviceRow(device) {
                        scope.launch {
                            runCatching { sync.logOut(device) }
                                .onSuccess { devices = it; toast("${device.name} was logged out") }
                                .onFailure { toast(it.message) }
                        }
                    }
                }
                McpCard(mcpLink, mcpError, mcpBusy) { turnOn ->
                    mcpBusy = true
                    scope.launch {
                        runCatching { sync.setMcp(turnOn) }
                            .onSuccess { mcpLink = it; mcpError = null }
                            .onFailure { toast(it.message) }
                        mcpBusy = false
                    }
                }
                TextButton(
                    enabled = !status.syncing,
                    onClick = { app.applicationScope.launch { sync.disconnect() } },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                ) { Text("Turn off sync on this phone") }
            }
        }
    }

    if (scanning) {
        QrScanner(
            hint = "Scan the code on the browser or phone you want to link",
            onCode = { code ->
                scanning = false
                runCatching { sync.read(code) }.onSuccess { scanned = it }.onFailure { toast(it.message) }
            },
            onDismiss = { scanning = false },
        )
    }
    scanned?.let { code ->
        AlertDialog(
            onDismissRequest = { scanned = null },
            icon = { Icon(Icons.Default.QrCodeScanner, contentDescription = null) },
            title = { Text("Link ${code.name}?") },
            text = { Text("It will be able to see and change everything you sync. You can log it out here at any time.") },
            confirmButton = {
                TextButton(onClick = {
                    scanned = null
                    scope.launch {
                        runCatching { sync.link(code) }
                            .onSuccess { toast("${code.name} is linked"); reload++ }
                            .onFailure { toast(it.message) }
                    }
                }) { Text("Link") }
            },
            dismissButton = { TextButton(onClick = { scanned = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LinkThisPhone(pairing: Pairing, onNewCode: () -> Unit, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        QrCode(pairing.code, description = "Code to scan from your other phone", modifier = Modifier.padding(vertical = 8.dp))
        if (pairing.expired) {
            Text("This code expired", color = MaterialTheme.colorScheme.error)
            Button(onClick = onNewCode) { Text("Show a new code") }
        }
    }
    TextButton(onClick = onCancel, colors = ButtonDefaults.textButtonColors()) { Text("Cancel") }
}

/** The MCP switch, and how to connect an AI app while it is on. */
@Composable
private fun McpCard(link: String?, error: String?, busy: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large, color = colors.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column {
            ListItem(
                headlineContent = { Text("MCP") },
                supportingContent = {
                    if (error != null) Text(error, color = colors.error)
                    else Text("Let AI apps read and edit your payments")
                },
                trailingContent = { Switch(checked = link != null, onCheckedChange = null, enabled = !busy) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.toggleable(link != null, enabled = !busy, role = Role.Switch, onValueChange = onChange),
            )
            if (link != null) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Claude or ChatGPT: add a custom connector with the link.", style = MaterialTheme.typography.bodyMedium)
                    Text("Claude Code: run the command.", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { copySecret(context, link) }) { Text("Copy link") }
                        OutlinedButton(onClick = { copySecret(context, "claude mcp add --transport http artha $link") }) {
                            Text("Copy command")
                        }
                    }
                    Text(
                        "Anyone with the link can read and edit your payments. Turn MCP off to end it.",
                        style = MaterialTheme.typography.bodySmall, color = colors.error,
                    )
                }
            }
        }
    }
}

/** Copies without showing the value in the clipboard preview: the link carries the sync key. */
private fun copySecret(context: Context, value: String) {
    val clip = ClipData.newPlainText("Artha MCP", value)
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    // Android 13 and later confirm a copy themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}

@Composable
private fun DeviceRow(device: LinkedDevice, onLogOut: () -> Unit) {
    val browser = listOf("Chrome", "Safari", "Firefox", "Edge", "Browser").any { device.name.startsWith(it) }
    ListItem(
        leadingContent = { Icon(if (browser) Icons.Default.Computer else Icons.Default.PhoneAndroid, contentDescription = null) },
        headlineContent = { Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(
                when {
                    device.you -> "This phone"
                    device.seen != null -> "Active ${formatRelativeTime(device.seen)}"
                    else -> "Linked, waiting for it to sync"
                },
            )
        },
        trailingContent = { if (!device.you) TextButton(onClick = onLogOut) { Text("Log out") } },
    )
}
