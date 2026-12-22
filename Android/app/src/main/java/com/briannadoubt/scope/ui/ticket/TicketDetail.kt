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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What the edit form holds. Remembers how the ticket looked when editing began, so only real changes are sent. */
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

    companion object {
        val saver = listSaver<Draft?, String>(
            save = { it?.run { listOf(title, status, priority.name, assignee, description) }.orEmpty() },
            restore = { if (it.isEmpty()) null else Draft(it[0], it[1], TicketPriority.valueOf(it[2]), it[3], it[4]) },
        )
    }
}

@Composable
fun TicketDetail(store: AppStore, open: OpenTicket, ticket: Ticket, beside: Boolean) {
    val scope = rememberCoroutineScope()
    var start by rememberSaveable(stateSaver = Draft.saver) { mutableStateOf(null) }
    var draft by rememberSaveable(stateSaver = Draft.saver) { mutableStateOf(null) }
    var isWorking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var isDeleting by remember { mutableStateOf(false) }
    val editing = draft
    SideEffect { open.hasEdits = editing != null && editing != start }

    fun change(work: suspend () -> Unit) {
        isWorking = true
        problem = null
        scope.launch {
            try {
                work()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                problem = e.userMessage
            } finally {
                isWorking = false
            }
        }
    }

    fun stopEditing() {
        draft = null
        start = null
    }

    BackHandler(editing != null && editing == start && !isWorking) { stopEditing() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(ticket.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton({ open.show(null) }) {
                        if (beside) Icon(Icons.Outlined.Close, "Close ticket")
                        else Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (isWorking) CircularProgressIndicator(Modifier.padding(end = 12.dp).size(22.dp))
                    if (editing == null) {
                        TextButton({ Draft(ticket).let { start = it; draft = it } }, enabled = store.canEdit && !isWorking) { Text("Edit") }
                    } else {
                        TextButton({ problem = null; stopEditing() }, enabled = !isWorking) { Text("Cancel") }
                        TextButton(
                            onClick = {
                                change {
                                    val update = editing.changesFrom(start ?: Draft(ticket))
                                    if (update != TicketUpdate()) store.updateTicket(ticket.id, update)
                                    stopEditing()
                                }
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
                problem?.let { ErrorNote(it) { problem = null } }
                if (editing != null) EditForm(store, ticket, editing, !isWorking) { draft = it }
                else TicketFacts(store, ticket) { isDeleting = true }
            }
        }
    }

    if (isDeleting) AlertDialog(
        onDismissRequest = { isDeleting = false },
        title = { Text("Delete ${ticket.id}?") },
        text = { Text("This action cannot be undone.") },
        confirmButton = {
            TextButton({ isDeleting = false; change { store.deleteTicket(ticket.id) } }) {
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
    val scope = rememberCoroutineScope()
    var title by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(TicketType.Story) }
    var priority by rememberSaveable { mutableStateOf(TicketPriority.Medium) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var isCreating by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val ids = store.columns.map { it.id }
    val status = chosen?.takeIf { it in ids } ?: "backlog".takeIf { it in ids } ?: ids.first()

    FormDialog("New ticket", { if (!isCreating) onClose() }, action = {
        TextButton(
            onClick = {
                isCreating = true
                problem = null
                scope.launch {
                    try {
                        store.createTicket(CreateTicket(title.trim(), type, status, priority, description.trim().ifEmpty { null }))
                        onClose()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        problem = e.userMessage
                    } finally {
                        isCreating = false
                    }
                }
            },
            enabled = title.isNotBlank() && !isCreating,
        ) { Text(if (isCreating) "Creating…" else "Create") }
    }) {
        problem?.let { ErrorNote(it) { problem = null } }
        TitleField(title, !isCreating) { title = it }
        Choice("Type", type, TicketType.entries, { it.label }) { type = it }
        Choice("Status", status, ids, store::statusLabel) { chosen = it }
        Choice("Priority", priority, TicketPriority.entries, { it.label }) { priority = it }
        DescriptionField(description, !isCreating) { description = it }
    }
}
