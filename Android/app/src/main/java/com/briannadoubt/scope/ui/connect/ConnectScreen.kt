@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.briannadoubt.scope.ui.connect

import android.os.Build
import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.Saver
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
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.net.discoverHubs
import com.briannadoubt.scope.net.fingerprintFor
import com.briannadoubt.scope.net.isCertificateProblem
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.SavedConnection
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.ErrorNote
import com.briannadoubt.scope.ui.FormDialog
import com.briannadoubt.scope.ui.Page
import com.briannadoubt.scope.ui.Section
import com.briannadoubt.scope.ui.Tag
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Finds a hub and connects to it. */
@Composable
fun ConnectScreen(store: AppStore, pairing: Pairing, onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val hubs by remember { discoverHubs(context) }.collectAsStateWithLifecycle(emptyList())
    // The address to start with, or null while the form is closed.
    var address by rememberSaveable { mutableStateOf<String?>(null) }
    var pairingHub by rememberSaveable(stateSaver = hubSaver) { mutableStateOf<HubInfo?>(null) }
    var chosen by rememberSaveable(stateSaver = hubSaver) { mutableStateOf<HubInfo?>(null) }
    val connecting = store.task("connect")
    // A saved connection that couldn't be opened says why here.
    var problem by remember { mutableStateOf(store.hubProblem) }

    BackHandler(onBack = onClose)
    LaunchedEffect(store.client) { if (store.client != null) onClose() }
    LaunchedEffect(connecting.failure) {
        val failure = connecting.failure ?: return@LaunchedEffect
        val hub = chosen ?: return@LaunchedEffect
        problem = failure.userMessage
        if (failure is HubException.Rejected) store.forgetPairing(hub)
        // The old pairing stays until a new one replaces it: this may be another computer at the same address.
        else if (failure.isCertificateProblem) problem = CHANGED_CERTIFICATE
        else return@LaunchedEffect
        chosen = null
        connecting.clear()
        pairingHub = hub
    }

    fun choose(hub: HubInfo) {
        problem = null
        when {
            store.isPaired(hub) -> {
                chosen = hub
                connecting.run { store.connectPaired(hub) }
            }
            hub.canPair -> pairingHub = hub
            else -> address = hub.baseUrl.toString().trimEnd('/')
        }
    }

    Scaffold(topBar = {
        TopAppBar({ Text("Find a hub") }, navigationIcon = {
            IconButton(onClose) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
        }, actions = {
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
                    HubRow(hub, store.isPaired(hub), connecting.isRunning && chosen?.id == hub.id, !connecting.isRunning) { choose(hub) }
                }
            }
            Scanning("Looking for more…")
        }
    }

    address?.let { RemoteDialog(store, hubs, it) { address = null } }
    pairingHub?.let { hub -> PairDialog(store, pairing, hub, problem) { pairingHub = null; problem = null } }
}

private val hubSaver = Saver<HubInfo?, String>(
    save = { hub -> hub?.let { HubJson.encodeToString(it) }.orEmpty() },
    restore = { text -> text.takeIf { it.isNotEmpty() }?.let { HubJson.decodeFromString<HubInfo>(it) } },
)

private const val CHANGED_CERTIFICATE =
    "This hub's certificate isn't the one this device was paired with. If Scope was set up again on that computer, " +
        "pair again. If not, this may be another computer at the same address."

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
private fun RemoteDialog(store: AppStore, hubs: List<HubInfo>, start: String, onClose: () -> Unit) {
    val task = store.task("remote")
    var address by rememberSaveable { mutableStateOf(start) }
    // Kept out of saved state, which the system may write to disk.
    var key by remember { mutableStateOf("") }
    val isConnecting = task.isRunning
    var problem by remember { mutableStateOf<String?>(null) }

    fun clear() {
        problem = null
        task.clear()
    }

    FormDialog("Remote", { if (!isConnecting) { clear(); onClose() } }, action = {
        TextButton(
            onClick = {
                val url = hubAddress(address)
                if (url == null) {
                    problem = "That isn't a hub address. Try one like https://scope-hub.fly.dev."
                    return@TextButton
                }
                clear()
                // A hub that announces itself also announces which authority must have signed its certificate.
                val connection = SavedConnection(url.toString(), key.trim().ifEmpty { null }, caFingerprint = hubs.fingerprintFor(url))
                task.run { store.connect(connection) }
            },
            enabled = !isConnecting && address.isNotBlank(),
        ) { Text(if (isConnecting) "Connecting…" else "Connect") }
    }) {
        (problem ?: task.problem)?.let { ErrorNote(it, ::clear) }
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
    val task = store.task("pair")
    val focus = remember { FocusRequester() }
    var code by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(Pairing.cleanDeviceName(Build.MODEL)) }
    val isPairing = task.isRunning
    val isPaired = pairing.justPaired == hub.id
    var note by remember { mutableStateOf(reason) }
    LaunchedEffect(Unit) { focus.requestFocus() }

    LaunchedEffect(task.failure) { if (task.failure != null && !isPaired) code = "" }

    fun close() {
        task.clear()
        pairing.justPaired = null
        onClose()
    }

    FormDialog("Pair with ${hub.name}", { if (!isPairing) close() }, action = {
        TextButton(
            onClick = {
                note = null
                task.run {
                    // A code works once. If only connecting failed, connect again with the pairing it made.
                    if (pairing.justPaired != hub.id) pairing.pair(hub, code, Pairing.cleanDeviceName(name))
                    store.connectPaired(hub)
                    pairing.justPaired = null
                }
            },
            enabled = !isPairing && (isPaired || code.length == 6 && Pairing.cleanDeviceName(name).isNotEmpty()),
        ) { Text(if (isPaired) "Connect" else if (isPairing) "Pairing…" else "Pair") }
    }) {
        (task.problem ?: note)?.let { ErrorNote(it) { note = null; task.clear() } }
        if (isPaired) {
            Text("This device is paired. Connect to open the hub’s boards.")
            return@FormDialog
        }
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
