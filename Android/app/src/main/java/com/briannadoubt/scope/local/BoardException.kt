package com.briannadoubt.scope.local

/** What can be wrong with a board on this device, or with an edit of it, in words for the user. */
sealed class BoardException(message: String) : Exception(message) {
    // Why a board can't be shown or changed.
    class NewerVersion : BoardException("A newer version of Scope changed this board. Update the app to open it. Nothing was lost.")
    class Damaged : BoardException("Scope can't read part of this board's file. The file was left as it is.")
    class Waiting : BoardException("This board hasn't arrived from your other device yet.")

    // Why an edit was refused.
    class NoTitle : BoardException("A ticket needs a title.")
    class TooLong : BoardException("That's too much text for one ticket.")
    class NotFound(id: String) : BoardException("$id isn't on this board anymore.")
    class NotAnEpic(id: String) : BoardException("$id isn't an epic.")
    class InsideItself(id: String) : BoardException("$id can't go inside itself.")
    class NotSaved : BoardException("Scope couldn't save this. Your device may be out of space.")
    class NotDeleted : BoardException("Scope couldn't delete all of this board. Try again.")

    // Locked boards.
    class WrongDevice : BoardException("This welcome is for another device.")
    class NotADevice : BoardException("That isn't a device.")
    class NotAMember : BoardException("This device isn't on this board anymore.")
    class AddedBefore : BoardException("That device was already added once.")
    class NotOnThisBoard : BoardException("That device isn't on this board.")
    class NotReadable : BoardException("Scope couldn't lock these changes so that other devices can read them.")
}
