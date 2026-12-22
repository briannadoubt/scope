@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.briannadoubt.scope.ui.connect

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.net.discoverHubs
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.SavedConnection
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.ErrorNote
import com.briannadoubt.scope.ui.FormDialog
import com.briannadoubt.scope.ui.Page
import com.briannadoubt.scope.ui.Section
import com.briannadoubt.scope.ui.Tag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
fun ConnectScreen(store: AppStore, pairing: Pairing) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val hubs by remember { discoverHubs(context) }.collectAsStateWithLifecycle(emptyList())
    // The address to start with, or null while the form is closed.
    var address by rememberSaveable { mutableStateOf<String?>(null) }
    var pairingHub by remember { mutableStateOf<HubInfo?>(null) }
    var connecting by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun choose(hub: HubInfo) {
        problem = null
        when {
            store.isPaired(hub) -> scope.launch {
                connecting = hub.id
                try {
                    store.connectPaired(hub)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (e is HubException.Rejected) {
                        store.forgetPairing(hub)
                        pairingHub = hub
                    }
                    problem = e.userMessage
                } finally {
                    connecting = null
                }
            }
            hub.canPair -> pairingHub = hub
            else -> address = hub.baseUrl.toString().trimEnd('/')
        }
    }

    Scaffold(topBar = {
        TopAppBar({ Text("Find a hub") }, actions = {
            if (hubs.isNotEmpty()) TextButton({ address = "" }) { Text("Connect to remote") }
        })
    }) { padding ->
        val modifier = Modifier.padding(padding)
        if (hubs.isEmpty()) {
            EmptyState(
                Icons.Outlined.Hub, "Connect to Scope",
                "Open your online boards from anywhere, or boards on a computer on this network.", modifier,
            ) {
                problem?.let { ErrorNote(it) }
                Button({ address = "" }, Modifier.fillMaxWidth()) { Text("Connect to remote") }
                Scanning("Looking for hubs on this network…")
            }
        } else Page(modifier) {
            problem?.let { ErrorNote(it) { problem = null } }
            Section("Available hubs") {
                hubs.forEachIndexed { index, hub ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    HubRow(hub, store.isPaired(hub), connecting == hub.id, connecting == null) { choose(hub) }
                }
            }
            Scanning("Looking for more…")
        }
    }

    address?.let { RemoteDialog(store, it) { address = null } }
    pairingHub?.let { hub -> PairDialog(store, pairing, hub, problem) { pairingHub = null; problem = null } }
}

@Composable
private fun Scanning(text: String) = Row(
    Modifier.padding(8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
) {
    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun HubRow(hub: HubInfo, isPaired: Boolean, isConnecting: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled, onClick = onClick).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (hub.isSecure) Icons.Outlined.Lock else Icons.Outlined.Lan, null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(hub.name, fontWeight = FontWeight.SemiBold)
            Text(hub.id, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Tag(hub.scheme.uppercase())
                if (isPaired) Tag("Paired", color = MaterialTheme.colorScheme.primary)
                hub.authMethods.forEach { Tag(if (it == "mtls") "Pairing" else if (it == "bearer") "API key" else it) }
            }
        }
        if (isConnecting) CircularProgressIndicator(Modifier.size(22.dp))
    }
}

/** Reads what someone typed as a hub address. A bare host means https. */
internal fun hubAddress(text: String): HttpUrl? {
    val trimmed = text.trim().trimEnd('/')
    if (trimmed.isEmpty() || ' ' in trimmed) return null
    return (if ("://" in trimmed) trimmed else "https://$trimmed").toHttpUrlOrNull()
}

@Composable
private fun RemoteDialog(store: AppStore, start: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(start) }
    // Kept out of saved state, which the system may write to disk.
    var key by remember { mutableStateOf("") }
    var isConnecting by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    FormDialog("Remote", onClose, action = {
        TextButton(
            onClick = {
                val url = hubAddress(address)
                if (url == null) {
                    problem = "That isn't a hub address. Try one like https://scope-hub.fly.dev."
                    return@TextButton
                }
                problem = null
                isConnecting = true
                scope.launch {
                    try {
                        store.connect(SavedConnection(url.toString(), key.trim().ifEmpty { null }))
                        onClose()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        problem = e.userMessage
                    } finally {
                        isConnecting = false
                    }
                }
            },
            enabled = !isConnecting && address.isNotBlank(),
        ) { Text(if (isConnecting) "Connecting…" else "Connect") }
    }) {
        problem?.let { ErrorNote(it) { problem = null } }
        OutlinedTextField(
            address, { address = it }, Modifier.fillMaxWidth(), !isConnecting, singleLine = true,
            label = { Text("Remote URL") }, placeholder = { Text("https://scope-hub.fly.dev") },
            supportingText = { Text("The address of the hub that keeps your online boards.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            key, { key = it }, Modifier.fillMaxWidth(), !isConnecting, singleLine = true,
            label = { Text("API key") }, placeholder = { Text("sk_…") },
            supportingText = { Text("The app keeps this encrypted with a key in the Android Keystore.") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        )
    }
}

@Composable
private fun PairDialog(store: AppStore, pairing: Pairing, hub: HubInfo, reason: String?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var code by remember { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(Pairing.cleanDeviceName(Build.MODEL)) }
    var isPairing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(reason) }
    LaunchedEffect(Unit) { focus.requestFocus() }

    FormDialog("Pair with ${hub.name}", { if (!isPairing) onClose() }, action = {
        TextButton(
            onClick = {
                problem = null
                isPairing = true
                scope.launch {
                    try {
                        pairing.pair(hub, code, Pairing.cleanDeviceName(name))
                        store.connectPaired(hub)
                        onClose()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        problem = e.userMessage
                        code = ""
                    } finally {
                        isPairing = false
                    }
                }
            },
            enabled = !isPairing && code.length == 6 && Pairing.cleanDeviceName(name).isNotEmpty(),
        ) { Text(if (isPairing) "Pairing…" else "Pair") }
    }) {
        problem?.let { ErrorNote(it) { problem = null } }
        Text("Run “scope pair” on the computer with the hub to get a code.")
        OutlinedTextField(
            code, { typed -> code = typed.filter { it in '0'..'9' }.take(6) }, Modifier.fillMaxWidth().focusRequester(focus), !isPairing,
            label = { Text("6-digit code") }, singleLine = true,
            textStyle = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            name, { name = it }, Modifier.fillMaxWidth(), !isPairing, label = { Text("Name of this device") }, singleLine = true,
            supportingText = { Text("Shown on the hub, so you can tell your devices apart.") },
        )
        if ("bearer" in hub.authMethods) {
            Text(
                "To use an API key instead, go back and choose Connect to remote.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
