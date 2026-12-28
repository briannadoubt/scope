package com.briannadoubt.scope.ui.devices

import android.animation.ValueAnimator
import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briannadoubt.scope.local.MeetingCode
import com.briannadoubt.scope.store.AddingDevice
import com.briannadoubt.scope.store.AddingDevice.Step
import com.briannadoubt.scope.ui.FormDialog
import com.briannadoubt.scope.ui.Green
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Adds a device to the person's own, or this one to theirs. Each side shows a code or scans
 * one, and both show the same emoji before anything is shared.
 */
@Composable
fun AddDeviceDialog(adding: AddingDevice, onClose: () -> Unit) {
    val step = adding.step
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(step is Step.Done) { if (step is Step.Done) haptics.performHapticFeedback(HapticFeedbackType.Confirm) }
    FormDialog(if (adding.letsIn) "Add a device" else "Join your devices", onClose, action = {}) {
        AnimatedContent(step, Modifier.fillMaxWidth(), contentKey = { it::class }, contentAlignment = Alignment.TopCenter, label = "step") { shown ->
            Column(
                Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (shown) {
                    Step.Scanning -> ScanStep(adding)
                    Step.Preparing -> Waiting("Getting ready…")
                    is Step.Showing -> ShowStep(shown.code, adding)
                    Step.Meeting -> Waiting("Connecting to your other device…")
                    is Step.Comparing -> CompareStep(shown, adding, onClose)
                    Step.Finishing -> Waiting("Sharing your boards…")
                    is Step.Done -> DoneStep(shown.name, onClose)
                    is Step.Failed -> FailedStep(shown.problem, adding::show)
                }
            }
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Column(
        Modifier.padding(vertical = 120.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Words(title: String, text: String) {
    Column(Modifier.widthIn(max = 420.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Text(
            title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
        )
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun IconText(icon: ImageVector, text: String) {
    Icon(icon, null, Modifier.padding(end = 8.dp).size(18.dp))
    Text(text)
}

/** So that a whole square is on screen under the title, also on a phone on its side. */
@Composable
private fun fittingSize() = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height.toDp() - 150.dp).coerceAtLeast(160.dp) }

private const val HOW_TO_ADD = "On the device that has your boards, open Scope’s settings and choose Add a device."

@Composable
private fun ShowStep(code: MeetingCode, adding: AddingDevice) {
    var hasExpired by remember(code) { mutableStateOf(false) }
    LaunchedEffect(code) {
        delay(5 * 60 * 1000)
        hasExpired = true
    }
    Box(Modifier.widthIn(max = 320.dp).widthIn(max = fittingSize()), Alignment.Center) {
        QrCodeView(remember(code) { QrCode(code.link) }, Modifier.fillMaxWidth().alpha(if (hasExpired) 0.15f else 1f))
        if (hasExpired) Button(adding::show) { Text("Show a new code") }
    }
    Words(
        "Scan this with your other device",
        if (adding.letsIn) "Open the camera there, or choose “I have Scope on another device” in Scope." else HOW_TO_ADD,
    )
    OutlinedButton(adding::scan) { IconText(Icons.Outlined.QrCodeScanner, "Scan a code instead") }
    NoCamera(code, adding::answer)
}

/** For two devices without a camera between them. */
@Composable
private fun NoCamera(code: MeetingCode, onFound: (MeetingCode) -> Unit) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isOpen by remember { mutableStateOf(false) }
    var isCopied by remember(code) { mutableStateOf(false) }
    var isWrong by remember { mutableStateOf(false) }
    TextButton({ isOpen = !isOpen }) {
        IconText(if (isOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, "No camera?")
    }
    AnimatedVisibility(isOpen) {
        Column(Modifier.widthIn(max = 360.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            Text(
                "Copy the code on one device and paste it on the other. It works once, for five minutes.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                OutlinedButton({
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Scope", code.link)))
                        isCopied = true
                    }
                }) { IconText(if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy, if (isCopied) "Copied" else "Copy code") }
                OutlinedButton({
                    scope.launch {
                        val data = clipboard.getClipEntry()?.clipData
                        val text = data?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                        val pasted = text?.let(MeetingCode::from)
                        if (pasted != null) onFound(pasted) else isWrong = true
                    }
                }) { IconText(Icons.Outlined.ContentPaste, "Paste") }
            }
            if (isWrong) Text("That isn’t a code from Scope.", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ScanStep(adding: AddingDevice) {
    CodeScanner(Modifier.widthIn(max = 360.dp).widthIn(max = fittingSize()).fillMaxWidth(), adding::answer)
    Words(
        "Point the camera at the code",
        if (adding.letsIn) "On the new device, open Scope and choose “I have Scope on another device”." else HOW_TO_ADD,
    )
    OutlinedButton(adding::show) { IconText(Icons.Outlined.QrCode2, "Show a code instead") }
}

@Composable
private fun CompareStep(step: Step.Comparing, adding: AddingDevice, onClose: () -> Unit) {
    Words("Do both devices show these?", "The same five, in the same order.")
    Row(Modifier.widthIn(max = 340.dp), Arrangement.spacedBy(10.dp)) {
        for (picture in step.emoji) Box(
            Modifier.weight(1f).aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(16.dp)),
            Alignment.Center,
        ) { Text(picture, fontSize = 30.sp / maxOf(1f, LocalDensity.current.fontScale), maxLines = 1) }
    }
    if (adding.letsIn) {
        Column(Modifier.widthIn(max = 340.dp).fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            Button(adding::letIn, Modifier.fillMaxWidth(), enabled = step.asking != null) {
                Text(step.asking?.let { "They match, add $it" } ?: "Waiting for the other device…", textAlign = TextAlign.Center)
            }
            TextButton(onClose, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("They’re different") }
        }
        Text(
            "It will get all your boards, now and later. If the emoji differ, somebody may be trying to get in between.",
            Modifier.widthIn(max = 420.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) { IconText(Icons.Outlined.TouchApp, "If they match, tap Add on the other device.") }
        CircularProgressIndicator()
    }
}

@Composable
private fun DoneStep(name: String?, onClose: () -> Unit) {
    // People who turn animations off just see that it worked.
    val moves = remember { ValueAnimator.areAnimatorsEnabled() }
    val landed = remember { Animatable(if (moves) 0f else 1f) }
    LaunchedEffect(Unit) { landed.animateTo(1f, spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessVeryLow)) }
    Box(Modifier.size(220.dp), Alignment.Center) {
        if (moves) QrCodeView(
            remember { QrCode("Welcome to Scope, on every device you have.") },
            Modifier.graphicsLayer { alpha = (1 - landed.value).coerceIn(0f, 1f) },
        ) { landed.value.coerceIn(0f, 1f) }
        Icon(
            Icons.Filled.CheckCircle, null,
            Modifier.size(110.dp).graphicsLayer {
                alpha = landed.value.coerceIn(0f, 1f)
                scaleX = 0.2f + 0.8f * landed.value
                scaleY = scaleX
            },
            Green,
        )
    }
    Words(
        name?.let { "$it is added" } ?: "You’re in",
        if (name == null) "Your boards are on their way. They stay on this device, also without a connection."
        else "It’s getting your boards now. You can remove it in Settings.",
    )
    Button(onClose, Modifier.widthIn(max = 280.dp).fillMaxWidth()) { Text("Done") }
}

@Composable
private fun FailedStep(problem: String, again: () -> Unit) {
    Column(Modifier.padding(vertical = 60.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.WarningAmber, null, Modifier.size(44.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        Words("Couldn’t add the device", problem)
        Button(again) { Text("Start again") }
    }
}
