package com.eternallite.app.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.eternallite.app.data.Settings
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.Protocol
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Asks for the Nearby runtime permissions. Provided by MainActivity. */
val LocalNearbyPermission = staticCompositionLocalOf<NearbyPermissionState> { error("not provided") }

class NearbyPermissionState(val granted: Boolean, val request: () -> Unit)

fun roleLabel(role: String?): String = when (role) {
    "RIDER" -> "Rider"
    "STORE" -> "Store node"
    "CUSTOMER" -> "Customer"
    null -> "Unknown"
    else -> role
}

/** Shown on Home when the relay cannot run because permissions are missing. */
@Composable
fun PermissionBanner() {
    val perm = LocalNearbyPermission.current
    if (perm.granted) return
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF4E5)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Allow nearby access", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "Lite mode passes orders between nearby phones over Bluetooth and Wi-Fi. Android asks you to allow this once.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(onClick = perm.request) { Text("Allow") }
        }
    }
}

@Composable
fun RelayScreen(onBack: () -> Unit, onDebug: () -> Unit) {
    val container = LocalContainer.current
    val scope = rememberCoroutineScope()
    val perm = LocalNearbyPermission.current
    val relayOn by container.settings.relayEnabled.collectAsState(initial = true)
    val role by container.settings.flow(Settings.ROLE).collectAsState(initial = null)
    val meshRole by container.settings.flow(Settings.MESH_ROLE).collectAsState(initial = null)
    val status by container.transportStatus.collectAsState()
    val peers by container.router.connectedPeers.collectAsState()
    val stats by container.router.stats.collectAsState()
    val carried by remember { container.packetList.map { it.size } }.collectAsState(initial = 0)
    val allowed by container.settings.allowedPeers.collectAsState(initial = emptySet())

    Screen(title = "Relay", onBack = onBack, actionLabel = "Debug tools", onAction = onDebug) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("This phone", style = MaterialTheme.typography.bodyMedium, color = Muted)
                    Text(container.nodeId, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text(roleLabel(meshRole ?: role), style = MaterialTheme.typography.titleMedium)
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Relay for nearby phones", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            if (relayOn) "On. Carries sealed orders it cannot read." else "Off. No nearby links. Your own orders still upload when you have internet.",
                            style = MaterialTheme.typography.bodyMedium, color = Muted,
                        )
                    }
                    Switch(checked = relayOn, onCheckedChange = { on -> scope.launch { container.settings.set(Settings.RELAY_ENABLED, if (on) "1" else "0") } })
                }
            }
            if (!perm.granted) item { PermissionBanner() }
            item {
                Text(status, style = MaterialTheme.typography.bodyLarge, color = if (status.startsWith("Nearby problem") || status.contains("missing")) BrandRed else Muted)
                if (allowed.isNotEmpty()) {
                    Text("Allowed peers only: ${allowed.joinToString(", ")}", style = MaterialTheme.typography.bodyMedium, color = WarnAmber, fontWeight = FontWeight.Bold)
                }
            }
            item { HorizontalDivider() }
            item {
                Text(
                    if (peers.isEmpty()) "No phones connected" else "Connected (${peers.size})",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                )
            }
            items(peers, key = { it.peerId }) { p ->
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFFE8F5EE), RoundedCornerShape(8.dp)).padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(p.nodeId, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                    Text(roleLabel(p.role), style = MaterialTheme.typography.titleMedium, color = OkGreen, fontWeight = FontWeight.Bold)
                }
            }
            item { HorizontalDivider() }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatRow("Packets carried now", carried.toString())
                    StatRow("Received from phones", stats.received.toString())
                    StatRow("Sent to phones", stats.forwarded.toString())
                    StatRow("Orders uploaded to server", stats.uploaded.toString())
                    StatRow("Dropped (duplicate, expired, forged)", stats.dropped.toString())
                }
            }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

@Composable
fun DebugScreen(onBack: () -> Unit) {
    val container = LocalContainer.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val forceOffline by container.settings.forceOffline.collectAsState(initial = false)
    val tamper by container.router.tamperArmedFlow.collectAsState()
    val log by container.router.log.collectAsState()
    val packets by container.packetList.collectAsState(initial = emptyList())
    val role by container.settings.flow(Settings.ROLE).collectAsState(initial = null)
    val meshRole by container.settings.flow(Settings.MESH_ROLE).collectAsState(initial = null)
    val now = tickingNow(1_000)

    var serverUrl by remember { mutableStateOf("") }
    var allowedText by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        serverUrl = container.settings.get(Settings.SERVER_URL).orEmpty()
        allowedText = container.settings.get(Settings.ALLOWED_PEERS).orEmpty()
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear all data?") },
            text = { Text("This deletes keys, orders, the menu and settings. The phone must be set up again, online.") },
            confirmButton = {
                TextButton(onClick = {
                    (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).clearApplicationUserData()
                }) { Text("Clear everything", color = BrandRed) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    Screen(title = "Debug tools", onBack = onBack) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Section("Server address") }
            item {
                OutlinedTextField(serverUrl, { serverUrl = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            }
            item {
                OutlinedButton(onClick = {
                    scope.launch {
                        container.settings.set(Settings.SERVER_URL, serverUrl.trim().trimEnd('/'))
                        container.connectivity.reportBackendOk()
                        container.uploader.kick()
                        saved = "Server address saved."
                    }
                }) { Text("Save server address") }
            }

            item { Section("Allowed peers (forces the demo chain)") }
            item {
                Text("Node ids this phone may connect to, separated by commas. Empty means anyone.", style = MaterialTheme.typography.bodyMedium, color = Muted)
                OutlinedTextField(allowedText, { allowedText = it.lowercase() }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("e.g. a1b2c3d4, e5f6a7b8") })
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            val clean = Settings.parsePeers(allowedText).joinToString(",")
                            container.settings.set(Settings.ALLOWED_PEERS, clean)
                            allowedText = clean
                            saved = if (clean.isEmpty()) "Allowed peers cleared: connect to anyone." else "Allowed peers saved."
                        }
                    }) { Text("Save") }
                    OutlinedButton(onClick = {
                        scope.launch { container.settings.set(Settings.ALLOWED_PEERS, ""); allowedText = ""; saved = "Allowed peers cleared." }
                    }) { Text("Clear") }
                }
            }
            saved?.let { msg -> item { Text(msg, color = OkGreen, style = MaterialTheme.typography.bodyMedium) } }

            item { HorizontalDivider() }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Force offline", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Treat internet as unavailable, even with signal.", style = MaterialTheme.typography.bodyMedium, color = Muted)
                    }
                    Switch(checked = forceOffline, onCheckedChange = { on -> scope.launch { container.settings.set(Settings.FORCE_OFFLINE, if (on) "1" else "0") } })
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Tamper next relayed order", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("Flips one byte in the next order this phone passes on. The server must reject it.", style = MaterialTheme.typography.bodyMedium, color = Muted)
                    Button(
                        onClick = { container.router.tamperNextRelayedOrder = !tamper },
                        colors = if (tamper) ButtonDefaults.buttonColors(containerColor = WarnAmber) else ButtonDefaults.buttonColors(),
                    ) { Text(if (tamper) "Armed: tap to disarm" else "Arm tamper") }
                }
            }

            item { Section("Role label (Nearby name only)") }
            item {
                val current = meshRole ?: role
                Column {
                    for ((value, label) in listOf("CUSTOMER" to "Customer", "RIDER" to "Rider", "STORE" to "Store node")) {
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = current == value, role = Role.RadioButton) {
                                scope.launch { container.settings.set(Settings.MESH_ROLE, value) }
                            }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = current == value, onClick = null)
                            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp))
                        }
                    }
                    Text("The dashboard label stays ${roleLabel(role)} (set at enrollment).", style = MaterialTheme.typography.bodyMedium, color = Muted)
                }
            }

            item { Section("Battery") }
            item {
                val start = container.relayStartBattery
                val nowPct = container.batteryPercent()
                val since = container.relayStartedAt?.let { agoText(it, now) } ?: "not started"
                Text("At relay start: ${start?.let { "$it%" } ?: "–"} ($since). Now: ${nowPct?.let { "$it%" } ?: "–"}.", style = MaterialTheme.typography.bodyLarge)
            }

            item { Section("Packets carried (${packets.size})") }
            if (packets.isEmpty()) item { Text("None.", color = Muted) }
            items(packets, key = { it.key }) { p ->
                val env = remember(p.envelopeJson) { runCatching { Packet.fromJson(p.envelopeJson) }.getOrNull() }
                val left = ((p.expiresAt - now) / 1000).coerceAtLeast(0)
                Column(Modifier.fillMaxWidth().background(Color(0xFFF0F2F5), RoundedCornerShape(6.dp)).padding(8.dp)) {
                    Text(
                        "${p.type} ${p.id.take(18)}" + (if (p.isOwn) "  (own)" else "") + (if (p.uploadRejected) "  REJECTED BY SERVER" else ""),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                    )
                    Text("hops left ${p.hopsLeft}, expires in ${left / 60}m ${left % 60}s", style = MaterialTheme.typography.bodySmall)
                    env?.let { Text("trace ${it.trace.joinToString(" > ")}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                }
            }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Event log", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        val text = buildString {
                            appendLine("Eternal Lite log, node ${container.nodeId}, ${roleLabel(meshRole ?: role)}")
                            appendLine("Status: ${container.transportStatus.value}")
                            log.reversed().forEach { appendLine("${timeFormat.format(Date(it.at))} ${it.text}") }
                        }
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share log"))
                    }) { Text("Share log") }
                }
            }
            if (log.isEmpty()) item { Text("Nothing yet.", color = Muted) }
            items(log.take(150)) { e ->
                Text("${timeFormat.format(Date(e.at))}  ${e.text}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }

            item { HorizontalDivider() }
            item {
                OutlinedButton(onClick = { confirmClear = true }, colors = ButtonDefaults.outlinedButtonColors(contentColor = BrandRed)) {
                    Text("Clear all data")
                }
            }
            item { Text("Protocol v${Protocol.VERSION}, node ${container.nodeId}", style = MaterialTheme.typography.bodySmall, color = Muted) }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
}
