package com.briannadoubt.scope.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Workspace(
    val id: String,
    val label: String = "",
    @SerialName("scope_dir") val scopeDir: String? = null,
    /** The ticket prefix, such as "SCP". */
    val key: String? = null,
    val name: String? = null,
    val description: String? = null,
    /** Markdown. */
    val overview: String? = null,
    /** "online" or "local" from a hub on a computer. A hosted hub leaves it out: all its boards are online. [ON_THIS_DEVICE] for a board of the app's own. */
    val kind: String? = null,
    /** The caller's role on an online board: owner, admin, member or viewer. */
    val role: String? = null,
) {
    val displayName: String get() = name?.takeIf { it.isNotEmpty() } ?: label
    val isOnThisDevice: Boolean get() = kind == ON_THIS_DEVICE

    companion object { const val ON_THIS_DEVICE = "device" }
}

@Serializable
data class HubMeta(
    val version: String = "",
    val hosted: Boolean = false,
    val remote: RemoteBinding? = null,
    val remoteLink: RemoteLink? = null,
) {
    /** For a hub whose folder still uses the older two-way sync. Null when it doesn't. */
    val remoteSyncDescription: String?
        get() = when {
            hosted -> null
            remote != null -> if (remote.connected) "Syncing to ${remote.displayName}" else "${remote.displayName} offline"
            remoteLink != null -> "Linked, not connected"
            else -> null
        }
}

@Serializable
data class RemoteBinding(
    val project: String = "",
    val connected: Boolean = false,
    val projectName: String? = null,
) {
    val displayName: String get() = projectName?.takeIf { it.isNotEmpty() } ?: project
}

@Serializable
data class RemoteLink(val project: String? = null)
