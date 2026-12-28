package com.briannadoubt.scope.ui.devices

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.PersonOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.briannadoubt.scope.local.Device
import com.briannadoubt.scope.local.DeviceSync
import com.briannadoubt.scope.local.MailboxPlace
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.Owner
import com.briannadoubt.scope.ui.ErrorNote
import com.briannadoubt.scope.ui.Fact
import com.briannadoubt.scope.ui.Section

/** The person's devices, for the settings: who shares the boards and how that is going. */
@Composable
fun DevicesSection(store: AppStore) {
    val sync = store.devices
    val task = store.task("devices")
    // The new name while it is being typed.
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<DeviceSync.Member?>(null) }
    var isStopping by rememberSaveable { mutableStateOf(false) }
    Section("Your devices") {
        SyncStatus(sync.status)
        task.problem?.let { ErrorNote(it, task::clear) }
        for (member in sync.members) MemberRow(member, !task.isRunning) { if (member.isThisDevice) name = Device.name else removing = member }
        Button({ store.addDevice(letsIn = true) }, Modifier.fillMaxWidth()) { Text("Add a device") }
        if (sync.canJoin) OutlinedButton({ store.addDevice(letsIn = false) }, Modifier.fillMaxWidth()) { Text("I have Scope on another device") }
        if (sync.isOn) TextButton({ isStopping = true }, Modifier.fillMaxWidth(), enabled = !task.isRunning, colors = destructive) { Text("Stop syncing here") }
        Quiet(
            if (sync.isOn) "Every device has all your boards. Changes are locked before they leave, so only your devices can read them."
            else "Your boards are only on this device. Add a device to have them there too. No account needed.",
        )
    }
    name?.let { typed ->
        AlertDialog(
            onDismissRequest = { name = null },
            title = { Text("Name this device") },
            text = { OutlinedTextField(typed, { name = it }, label = { Text("Name") }, singleLine = true) },
            confirmButton = { TextButton({ name = null; task.run { sync.renameThisDevice(typed) } }) { Text("Save") } },
            dismissButton = { TextButton({ name = null }) { Text("Cancel") } },
        )
    }
    removing?.let { member ->
        Confirm("Remove ${member.name}?", "It keeps what it already has, but gets nothing new.", "Remove", { removing = null }) {
            task.run {
                store.owner.check()
                sync.remove(member.id)
            }
        }
    }
    if (isStopping) Confirm(
        "Stop syncing on this device?", "Your boards stay here and on your other devices, but changes no longer reach each other.",
        "Stop syncing", { isStopping = false },
    ) { task.run { sync.leave() } }
}

private val destructive @Composable get() = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)

@Composable
private fun Quiet(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Confirm(title: String, text: String, action: String, onClose: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = { TextButton({ onClose(); onConfirm() }, colors = destructive) { Text(action) } },
    dismissButton = { TextButton(onClose) { Text("Cancel") } },
)

@Composable
private fun MemberRow(member: DeviceSync.Member, isEnabled: Boolean, onChange: () -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(member.name)
            if (member.isThisDevice) Quiet("This device")
        }
        val action = if (member.isThisDevice) "Rename" else "Remove"
        TextButton(
            onChange, Modifier.semantics { contentDescription = "$action ${member.name}" }, isEnabled,
            colors = if (member.isThisDevice) ButtonDefaults.textButtonColors() else destructive,
        ) { Text(action) }
    }
}

@Composable
private fun SyncStatus(status: DeviceSync.Status) {
    val (icon: ImageVector?, text) = when (status) {
        DeviceSync.Status.Off -> return
        DeviceSync.Status.Syncing -> null to "Syncing…"
        DeviceSync.Status.UpToDate -> Icons.Outlined.CheckCircle to "Up to date"
        DeviceSync.Status.Offline -> Icons.Outlined.WifiOff to "Offline. Changes are sent when you’re back."
        DeviceSync.Status.Removed -> Icons.Outlined.PersonOff to "This device was removed from your others. Its boards are still here."
        is DeviceSync.Status.Problem -> Icons.Outlined.WarningAmber to status.text
    }
    val color = if (status is DeviceSync.Status.Problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), color) else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, color = color)
    }
}

/** Which mailbox a board's changes go through. Only for a board that is on other devices, too. */
@Composable
fun BoardMailbox(store: AppStore, board: Workspace) {
    val address = store.devices.addresses[board.id] ?: return
    val task = store.task("mailbox ${board.id}")
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    val isUsual = address == MailboxPlace.STANDARD
    fun move(to: String) {
        typed = null
        task.run { store.devices.move(board.id, to) }
    }
    Section("Mailbox") {
        Fact("Mailbox", if (isUsual) "Scope’s" else address.removePrefix("https://"))
        task.problem?.let { ErrorNote(it, task::clear) }
        OutlinedButton({ typed = if (isUsual) "" else address }, Modifier.fillMaxWidth(), enabled = !task.isRunning) { Text("Change mailbox") }
        Quiet("Your devices leave locked changes here for each other. The mailbox can’t read them, and you can run your own.")
    }
    typed?.let { text ->
        val new = MailboxPlace.address(text)
        AlertDialog(
            onDismissRequest = { typed = null },
            title = { Text("Change mailbox") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("All your devices move this board to it.")
                    OutlinedTextField(
                        text, { typed = it }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                        placeholder = { Text("https://mailbox.example.com") }, isError = text.isNotBlank() && new == null,
                        supportingText = { if (text.isNotBlank() && new == null) Text("Enter an address that starts with https://.") },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    )
                    if (!isUsual) TextButton({ move(MailboxPlace.STANDARD) }) { Text("Use Scope’s") }
                }
            },
            confirmButton = { TextButton({ new?.let(::move) }, enabled = new != null && new != address) { Text("Use this one") } },
            dismissButton = { TextButton({ typed = null }) { Text("Cancel") } },
        )
    }
}

/**
 * Asks for a fingerprint, a face or the screen lock when [owner] wants to know who this is.
 * A device without a screen lock has nothing to ask for.
 */
@Composable
fun OwnerCheck(owner: Owner) {
    val context = LocalContext.current
    var isAsking by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(StartActivityForResult()) {
        isAsking = false
        owner.request?.complete(it.resultCode == Activity.RESULT_OK)
    }
    val request = owner.request
    LaunchedEffect(request) {
        if (request == null || isAsking) return@LaunchedEffect
        // Works the same on every version since Android 8, and also takes a fingerprint or face.
        @Suppress("DEPRECATION")
        val screen = context.getSystemService(KeyguardManager::class.java)
            .createConfirmDeviceCredentialIntent("Is it you?", "Choose which devices can open your boards.")
        if (screen == null) {
            request.complete(true)
        } else {
            isAsking = true
            ask.launch(screen)
        }
    }
}
