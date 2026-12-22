package com.briannadoubt.scope.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.PriorityHigh
import androidx.compose.material.icons.outlined.Remove
import com.briannadoubt.scope.model.RelationType
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketType

private val Light = lightColorScheme(
    primary = Color(0xFF1D5BD6), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF), onPrimaryContainer = Color(0xFF0A2A6B),
    secondary = Color(0xFF515B6E), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0E5EF), onSecondaryContainer = Color(0xFF1C2433),
    background = Color(0xFFF7F8FA), onBackground = Color(0xFF14161B),
    surface = Color(0xFFF7F8FA), onSurface = Color(0xFF14161B),
    surfaceVariant = Color(0xFFE4E7ED), onSurfaceVariant = Color(0xFF535A68),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF1F3F6),
    surfaceContainer = Color(0xFFECEEF2), surfaceContainerHigh = Color(0xFFE6E9EE), surfaceContainerHighest = Color(0xFFE0E3E9),
    surfaceBright = Color.White,
    outline = Color(0xFF7B8291), outlineVariant = Color(0xFFD0D4DC),
    error = Color(0xFFB3261E), onError = Color.White, errorContainer = Color(0xFFFCE0DD), onErrorContainer = Color(0xFF5F1410),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF9DBBFF), onPrimary = Color(0xFF08245C),
    primaryContainer = Color(0xFF20407F), onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFBCC5D6), onSecondary = Color(0xFF263041),
    secondaryContainer = Color(0xFF303847), onSecondaryContainer = Color(0xFFDDE3EF),
    background = Color(0xFF0D0E12), onBackground = Color(0xFFE8EAEF),
    surface = Color(0xFF0D0E12), onSurface = Color(0xFFE8EAEF),
    surfaceVariant = Color(0xFF2B2F38), onSurfaceVariant = Color(0xFFA7AEBC),
    surfaceContainerLowest = Color(0xFF08090C), surfaceContainerLow = Color(0xFF14161B),
    surfaceContainer = Color(0xFF191B21), surfaceContainerHigh = Color(0xFF22252C), surfaceContainerHighest = Color(0xFF2C3038),
    surfaceBright = Color(0xFF24272F),
    outline = Color(0xFF7D8493), outlineVariant = Color(0xFF353A45),
    error = Color(0xFFFFB4AB), onError = Color(0xFF601410), errorContainer = Color(0xFF5B1F1B), onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun ScopeTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)

/** Moves a color toward the text color until it can be read on this theme's background. */
@Composable
fun Color.readable(): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return if (dark) lerp(this, Color.White, 0.45f) else lerp(this, Color.Black, 0.3f)
}

val Red = Color(0xFFDC3B30)
val Orange = Color(0xFFD9730D)
val Blue = Color(0xFF2563EB)
val Purple = Color(0xFF8B45D6)
val Green = Color(0xFF16A34A)
val Gray = Color(0xFF6B7280)

fun columnColor(hex: String): Color {
    val value = hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16) ?: return Gray
    return Color(0xFF000000 or value)
}

val TicketPriority.color: Color
    get() = when (this) {
        TicketPriority.Low -> Gray
        TicketPriority.Medium -> Blue
        TicketPriority.High -> Orange
        TicketPriority.Urgent -> Red
    }

val TicketPriority.icon: ImageVector
    get() = when (this) {
        TicketPriority.Low -> Icons.Outlined.ArrowDownward
        TicketPriority.Medium -> Icons.Outlined.Remove
        TicketPriority.High -> Icons.Outlined.ArrowUpward
        TicketPriority.Urgent -> Icons.Outlined.PriorityHigh
    }

val TicketType.color: Color
    get() = when (this) {
        TicketType.Story -> Blue
        TicketType.Bug -> Red
        TicketType.Epic -> Purple
    }

val TicketType.icon: ImageVector
    get() = when (this) {
        TicketType.Story -> Icons.Outlined.BookmarkBorder
        TicketType.Bug -> Icons.Outlined.BugReport
        TicketType.Epic -> Icons.Outlined.Bolt
    }

val RelationType.color: Color
    get() = when (this) {
        RelationType.Blocks, RelationType.BlockedBy -> Red
        RelationType.RelatesTo -> Blue
        RelationType.Duplicates, RelationType.DuplicateOf -> Purple
    }
