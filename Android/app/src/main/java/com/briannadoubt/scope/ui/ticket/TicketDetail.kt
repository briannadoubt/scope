@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.briannadoubt.scope.ui.ticket

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketType
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.model.statusName
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.Choice
import com.briannadoubt.scope.ui.ErrorNote
import com.briannadoubt.scope.ui.Fact
import com.briannadoubt.scope.ui.FormDialog
import com.briannadoubt.scope.ui.Page
import com.briannadoubt.scope.ui.Section
import com.briannadoubt.scope.ui.Tag
import com.briannadoubt.scope.ui.dateText
import com.briannadoubt.scope.ui.markdown.Markdown
import kotlinx.serialization.Serializable

/** What the edit form holds. */
@Serializable
data class Draft(
    val title: String,
    val status: String,
    val priority: TicketPriority,
    val assignee: String,
    val description: String,
) {
    constructor(ticket: Ticket) :
        this(ticket.title, ticket.status, ticket.priority, ticket.assignee.orEmpty(), ticket.description.orEmpty())

    fun changesFrom(start: Draft) = TicketUpdate(
        title = title.trim().takeIf { it != start.title },
        status = status.takeIf { it != start.status },
        priority = priority.takeIf { it != start.priority },
        assignee = assignee.trim().takeIf { it != start.assignee },
        description = description.takeIf { it != start.description },
    )
}

@Composable
fun TicketDetail(store: AppStore, open: OpenTicket, ticket: Ticket, beside: Boolean) {
    val task = store.task("change ${store.selected?.id} ${ticket.id}")
    var isDeleting by rememberSaveable { mutableStateOf(false) }
    val editing = open.draft
    val isWorking = task.isRunning

    fun stopEditing() {
        task.clear()
        open.stopEditing()
    }

    LaunchedEffect(task.isDone) { if (task.isDone) stopEditing() }
    BackHandler(editing != null && !open.hasEdits && !isWorking) { stopEditing() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(ticket.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    CloseTicketButton(open, beside)
                },
                actions = {
                    if (isWorking) CircularProgressIndicator(Modifier.padding(end = 12.dp).size(22.dp))
                    if (editing == null) {
                        TextButton({ task.clear(); open.edit(ticket) }, enabled = store.canEdit && !isWorking) { Text("Edit") }
                    } else {
                        TextButton(::stopEditing, enabled = !isWorking) { Text("Cancel") }
                        TextButton(
                            onClick = {
                                val update = editing.changesFrom(open.start ?: Draft(ticket))
                                task.run { if (update != TicketUpdate()) store.updateTicket(ticket.id, update) }
                            },
                            enabled = store.canEdit && !isWorking && editing.title.isNotBlank(),
                        ) { Text("Save") }
                    }
                },
            )
        },
    ) { padding ->
        // Reading and editing scroll separately, so the form starts at its title.
        key(editing != null) {
            Page(Modifier.padding(padding)) {
                task.problem?.let { ErrorNote(it, task::clear) }
                if (editing != null) EditForm(store, ticket, editing, !isWorking) { open.draft = it }
                else TicketFacts(store, ticket) { isDeleting = true }
            }
        }
    }

    if (isDeleting) AlertDialog(
        onDismissRequest = { isDeleting = false },
        title = { Text("Delete ${ticket.id}?") },
        text = { Text("This action cannot be undone.") },
        confirmButton = {
            TextButton({ isDeleting = false; task.run { store.deleteTicket(ticket.id) } }) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ isDeleting = false }) { Text("Cancel") } },
    )
}

@Composable
private fun TicketFacts(store: AppStore, ticket: Ticket, onDelete: () -> Unit) {
    SelectionContainer {
        Text(ticket.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    }
    Section("Details") {
        ticket.formerId?.let { Fact("Was", it) }
        Fact("Type", ticket.type.label)
        Fact("Status", store.statusLabel(ticket.status))
        Fact("Priority", ticket.priority.label)
        Fact("Assignee", ticket.assignee?.takeIf { it.isNotBlank() } ?: "Unassigned")
        ticket.parentId?.let { id ->
            Fact("Part of", listOfNotNull(id, store.tickets.firstOrNull { it.id == id }?.title).joinToString(" · "))
        }
    }
    Section("Description") {
        val text = ticket.description
        if (text.isNullOrBlank()) Text("No description", color = MaterialTheme.colorScheme.onSurfaceVariant) else Markdown(text)
    }
    if (ticket.labels.isNotEmpty()) Section("Labels") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ticket.labels.forEach { Tag(it) }
        }
    }
    Section("Dates") {
        Fact("Created", ticket.createdAt.dateText())
        Fact("Updated", ticket.updatedAt.dateText())
    }
    TextButton(onDelete, Modifier.fillMaxWidth(), enabled = store.canEdit) {
        Text("Delete ticket", color = if (store.canEdit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline)
    }
}

fun AppStore.statusLabel(status: String): String = columns.firstOrNull { it.id == status }?.label ?: statusName(status)

@Composable
private fun EditForm(store: AppStore, ticket: Ticket, draft: Draft, enabled: Boolean, onChange: (Draft) -> Unit) {
    TitleField(draft.title, enabled) { onChange(draft.copy(title = it)) }
    // The hub doesn't change a ticket's type, so there is nothing to pick.
    Fact("Type", ticket.type.label)
    val statuses = store.columns.map { it.id }.let { if (draft.status in it) it else listOf(draft.status) + it }
    Choice("Status", draft.status, statuses, store::statusLabel) { onChange(draft.copy(status = it)) }
    Choice("Priority", draft.priority, TicketPriority.entries, { it.label }) { onChange(draft.copy(priority = it)) }
    OutlinedTextField(
        draft.assignee, { onChange(draft.copy(assignee = it)) }, Modifier.fillMaxWidth(), enabled,
        label = { Text("Assignee") }, singleLine = true,
    )
    DescriptionField(draft.description, enabled) { onChange(draft.copy(description = it)) }
}

@Composable
private fun TitleField(value: String, enabled: Boolean, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), enabled, label = { Text("Title") },
    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
)

@Composable
private fun DescriptionField(value: String, enabled: Boolean, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), enabled, label = { Text("Description") }, minLines = 6,
    supportingText = { Text("Markdown works here.") },
    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
)

@Composable
fun NewTicketDialog(store: AppStore, onClose: () -> Unit) {
    val task = store.task("create")
    var title by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(TicketType.Story) }
    var priority by rememberSaveable { mutableStateOf(TicketPriority.Medium) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val isCreating = task.isRunning
    val ids = store.columns.map { it.id }
    val status = chosen?.takeIf { it in ids } ?: "backlog".takeIf { it in ids } ?: ids.first()

    fun close() {
        task.clear()
        onClose()
    }
    LaunchedEffect(task.isDone) { if (task.isDone) close() }

    FormDialog("New ticket", { if (!isCreating) close() }, action = {
        TextButton(
            onClick = {
                val ticket = CreateTicket(title.trim(), type, status, priority, description.trim().ifEmpty { null })
                task.run { store.createTicket(ticket) }
            },
            enabled = title.isNotBlank() && !isCreating,
        ) { Text(if (isCreating) "Creating…" else "Create") }
    }) {
        task.problem?.let { ErrorNote(it, task::clear) }
        TitleField(title, !isCreating) { title = it }
        Choice("Type", type, TicketType.entries, { it.label }) { type = it }
        Choice("Status", status, ids, store::statusLabel) { chosen = it }
        Choice("Priority", priority, TicketPriority.entries, { it.label }) { priority = it }
        DescriptionField(description, !isCreating) { description = it }
    }
}
