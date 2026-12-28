package com.briannadoubt.scope.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.briannadoubt.scope.local.BoardException
import com.briannadoubt.scope.local.Device
import com.briannadoubt.scope.local.DeviceKeys
import com.briannadoubt.scope.local.DeviceSync
import com.briannadoubt.scope.local.MailboxException
import com.briannadoubt.scope.local.Meeting
import com.briannadoubt.scope.local.MeetingCode
import com.briannadoubt.scope.local.MeetingException
import com.briannadoubt.scope.local.MeetingPlace
import com.briannadoubt.scope.local.OfflineException
import com.briannadoubt.scope.local.WebMeetingPlace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Letting a device in, or being let in, one step at a time. One device shows a code and
 * the other scans it, whichever way round suits them. It outlives the screen, so that
 * turning the device doesn't start everything again.
 */
@Stable
class AddingDevice(
    letsIn: Boolean,
    private val sync: DeviceSync,
    private val scope: CoroutineScope,
    /** Throws unless the device's owner is there. */
    private val checkOwner: suspend () -> Unit,
    private val hasNetwork: () -> Boolean = { true },
    private val place: (String) -> MeetingPlace = { WebMeetingPlace(it) },
) {
    sealed interface Step {
        data object Scanning : Step
        data object Preparing : Step
        data class Showing(val code: MeetingCode) : Step

        /** The code was scanned. Both devices are agreeing on keys. */
        data object Meeting : Step

        /** Both show these. [asking] is who wants in, once this device is the one to decide. */
        data class Comparing(val emoji: List<String>, val asking: String?) : Step
        data object Finishing : Step
        data class Done(val name: String?) : Step
        data class Failed(val problem: String) : Step
    }

    var step by mutableStateOf<Step>(Step.Scanning)
        private set

    /** Whether this device has the boards, and so lets the other one in. */
    var letsIn by mutableStateOf(letsIn)
        private set

    private var meeting: Meeting? = null
    private var asking: Meeting.Guest? = null
    private var work: Job? = null
    private var ownerIsHere = false

    /** Looks for a code with the camera. */
    fun scan() {
        stop()
        step = Step.Scanning
    }

    /** Shows a new code. An older one stops working. */
    fun show() = run {
        step = Step.Preparing
        prepare()
        val address = sync.meetingAddress()
        val (meeting, code) = aside { Meeting.showing(if (letsIn) MeetingCode.Role.HasBoards else MeetingCode.Role.WantsIn, address, place) }
        step = Step.Showing(code)
        meet(meeting)
    }

    /** Answers a code another device shows, which also says who has the boards. */
    fun answer(code: MeetingCode) = run {
        letsIn = code.role == MeetingCode.Role.WantsIn
        step = Step.Preparing
        prepare()
        step = Step.Meeting
        meet(aside { Meeting.scanned(code, place) })
    }

    /** The person saw the same emoji on both devices. */
    fun letIn() {
        val meeting = meeting ?: return
        val asking = asking ?: return
        run {
            step = Step.Finishing
            aside { meeting.checkForOthers() }
            val invitation = sync.add(asking.card)
            try {
                aside { meeting.letIn(invitation) }
            } catch (e: Exception) {
                // It never got its invitation, so it isn't one of the person's devices.
                withContext(NonCancellable) { runCatching { sync.remove(asking.card.id) } }
                throw e
            }
            step = Step.Done(asking.name)
        }
    }

    /** Stops whatever is going on, and tells the other device if it waits for an answer. */
    fun stop() {
        work?.cancel()
        val meeting = meeting
        if (step is Step.Comparing && meeting != null && asking != null) scope.launch(Dispatchers.Default) { runCatching { meeting.decline() } }
        this.meeting = null
        asking = null
    }

    private suspend fun prepare() {
        if (letsIn) {
            if (!ownerIsHere) checkOwner()
            ownerIsHere = true
            sync.prepareToAdd()
        } else if (!sync.canJoin) {
            throw DeviceSync.SyncException.HasOtherDevices()
        }
    }

    private suspend fun meet(meeting: Meeting) {
        this.meeting = meeting
        aside { meeting.meet() }
        step = Step.Comparing(meeting.emoji, null)
        if (letsIn) {
            val guest = aside { meeting.guest() }
            asking = guest
            step = Step.Comparing(meeting.emoji, guest.name)
        } else {
            val device = aside { DeviceKeys.make() }
            val invitation = aside { meeting.askToJoin(device, Device.name) }
            step = Step.Finishing
            sync.join(invitation, device)
            step = Step.Done(null)
        }
    }

    /** Away from the main thread. */
    private suspend fun <T> aside(work: suspend () -> T): T = withContext(Dispatchers.Default) { work() }

    private fun run(steps: suspend () -> Unit) {
        work?.cancel()
        work = scope.launch {
            try {
                steps()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                step = Step.Failed(explain(e))
            }
        }
    }

    private fun explain(e: Exception): String = when {
        e is MeetingException || e is MailboxException || e is BoardException || e is DeviceSync.SyncException || e is Owner.NotConfirmed -> e.message!!
        e !is OfflineException -> "Something went wrong. Try again."
        !hasNetwork() -> "This device isn't connected to the internet. Connect it and try again."
        else -> "Scope can't reach the mailbox your devices use. Check the connection and try again."
    }
}
