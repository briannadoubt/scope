@file:OptIn(ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui.connect

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.briannadoubt.scope.local.LocalBoards
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.ErrorNote
import com.briannadoubt.scope.ui.FormDialog

/** Shown until there is a board: start one on this device, get those on another one, or open a hub's. */
@Composable
fun WelcomeScreen(store: AppStore, onConnect: () -> Unit) {
    var isStarting by rememberSaveable { mutableStateOf(false) }
    Scaffold { padding ->
        EmptyState(
            Icons.Outlined.Layers, "Welcome to Scope",
            "Start a board and it’s kept on this device. You don’t need an account or a connection.", Modifier.padding(padding),
        ) {
            // A saved hub that couldn't be opened says why here.
            store.hubProblem?.let { ErrorNote(it) }
            Button({ isStarting = true }, Modifier.fillMaxWidth()) { Text("Start a board") }
            OutlinedButton({ store.addDevice(letsIn = false) }, Modifier.fillMaxWidth()) { Text("I have Scope on another device") }
            TextButton(onConnect, Modifier.fillMaxWidth()) { Text("Connect to a hub") }
        }
    }
    if (isStarting) StartBoardDialog(store, store::open) { isStarting = false }
}

/** Names a new board on this device. */
@Composable
fun StartBoardDialog(store: AppStore, onStarted: (Workspace) -> Unit, onClose: () -> Unit) {
    val task = store.task("start board")
    val focus = remember { FocusRequester() }
    var name by rememberSaveable { mutableStateOf("") }
    // What was typed for the prefix. Until then it is the one made from the name.
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    val key = typed ?: name.trim().ifEmpty { null }?.let(LocalBoards::key).orEmpty()
    val isValid = LocalBoards.isValid(key)
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun close() {
        task.clear()
        onClose()
    }
    LaunchedEffect(task.isDone) { if (task.isDone) close() }

    FormDialog("New board", { if (!task.isRunning) close() }, action = {
        TextButton(
            onClick = { task.run { onStarted(store.startBoard(name.trim(), key)) } },
            enabled = name.isNotBlank() && isValid && !task.isRunning,
        ) { Text("Start") }
    }) {
        task.problem?.let { ErrorNote(it, task::clear) }
        OutlinedTextField(
            name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") },
            placeholder = { Text("Kitchen remodel") }, singleLine = true,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            key, { typed = it.uppercase() }, Modifier.fillMaxWidth(), label = { Text("Ticket prefix") },
            placeholder = { Text("KR") }, singleLine = true, isError = key.isNotEmpty() && !isValid,
            supportingText = {
                val example = key.ifEmpty { "KR" }
                Text(
                    if (key.isEmpty() || isValid) "Tickets are numbered $example-1, $example-2 and so on."
                    else "Use 2 to 10 letters and numbers, starting with a letter.",
                )
            },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        )
    }
}
