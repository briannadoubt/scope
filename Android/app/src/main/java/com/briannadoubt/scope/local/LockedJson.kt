package com.briannadoubt.scope.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads JSON the way every version of Scope must, so one packet can't mean two things.
 * Ordinary parsers disagree about repeated fields, huge numbers, deep nesting and broken
 * text. `docs/locked-sync-format.md` has the rules, and `src/locked-json.js` matches this.
 */
class LockedJson private constructor(private val text: String, private val loose: Boolean) {
    companion object {
        private const val DEPTH = 64
        private val numberForm = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
        private val wholeNumber = Regex("[0-9]{1,10}")
        private val changeId = Regex("[A-Za-z0-9_-]{1,64}")

        /** A packet's first line. */
        fun header(line: String): JsonObject? = LockedJson(line, loose = false).read()

        /** A line of a change log. Also takes spaces, any number and broken text. */
        fun line(line: String): JsonObject? = LockedJson(line, loose = true).read()

        /** The id a change has, or null if these aren't the fields of a change. */
        fun changeId(line: JsonObject?): String? = line?.get("id").string?.takeIf(changeId::matches)
    }

    private class NotAllowed : Exception()

    private var at = 0
    private val here: Char? get() = text.getOrNull(at)

    private fun read(): JsonObject? = try {
        space()
        val made = objectAt(1)
        space()
        made.takeIf { at == text.length }
    } catch (_: NotAllowed) {
        null
    }

    private fun space() {
        while (loose && (here == ' ' || here == '\t' || here == '\r')) at++
    }

    private fun take(character: Char): Boolean = (here == character).also { if (it) at++ }

    private fun next(character: Char) {
        if (!take(character)) throw NotAllowed()
    }

    private fun string(): String {
        next('"')
        val made = StringBuilder()
        while (true) {
            val character = here ?: throw NotAllowed()
            if (character < ' ') throw NotAllowed()
            at++
            if (character == '"') break
            made.append(if (character == '\\') escaped() else character)
        }
        val string = made.toString()
        val whole = string.wellFormed()
        if (!loose && whole != string) throw NotAllowed()
        return whole
    }

    private fun escaped(): Char {
        val escape = here ?: throw NotAllowed()
        at++
        return when (escape) {
            '"', '\\', '/' -> escape
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                var unit = 0
                repeat(4) {
                    val digit = when (val character = here) {
                        in '0'..'9' -> character!! - '0'
                        in 'a'..'f' -> character!! - 'a' + 10
                        in 'A'..'F' -> character!! - 'A' + 10
                        else -> throw NotAllowed()
                    }
                    unit = unit * 16 + digit
                    at++
                }
                unit.toChar()
            }
            else -> throw NotAllowed()
        }
    }

    private fun value(depth: Int): JsonElement {
        if (depth > DEPTH) throw NotAllowed()
        return when (here) {
            '{' -> objectAt(depth)
            '[' -> array(depth)
            '"' -> JsonPrimitive(string())
            't' -> word("true", JsonPrimitive(true))
            'f' -> word("false", JsonPrimitive(false))
            'n' -> word("null", JsonNull)
            else -> number()
        }
    }

    private fun word(word: String, meaning: JsonElement): JsonElement {
        if (!text.startsWith(word, at)) throw NotAllowed()
        at += word.length
        return meaning
    }

    private fun number(): JsonElement {
        val digits = numberForm.matchAt(text, at)?.value ?: throw NotAllowed()
        at += digits.length
        if (!loose) return JsonPrimitive(digits.takeIf(wholeNumber::matches)?.toLong()?.takeIf { it <= Int.MAX_VALUE } ?: throw NotAllowed())
        digits.toLongOrNull()?.let { return JsonPrimitive(it) }
        // `3.0` is the whole number 3 to the other versions too.
        val number = digits.toDouble()
        return if (number == number.toLong().toDouble()) JsonPrimitive(number.toLong()) else JsonPrimitive(number)
    }

    private fun array(depth: Int): JsonArray {
        next('[')
        space()
        val items = mutableListOf<JsonElement>()
        if (take(']')) return JsonArray(items)
        while (true) {
            space()
            items += value(depth + 1)
            space()
            if (take(']')) return JsonArray(items)
            next(',')
        }
    }

    private fun objectAt(depth: Int): JsonObject {
        next('{')
        space()
        val fields = mutableMapOf<String, JsonElement>()
        if (take('}')) return JsonObject(fields)
        while (true) {
            space()
            val name = string()
            if (name in fields) throw NotAllowed()
            space()
            next(':')
            space()
            fields[name] = value(depth + 1)
            space()
            if (take('}')) return JsonObject(fields)
            next(',')
        }
    }
}

/** With a question mark in place of every half emoji, which can't be written as UTF-8. */
fun String.wellFormed(): String {
    if (none { it.isSurrogate() }) return this
    val made = StringBuilder(length)
    var at = 0
    while (at < length) {
        val isPair = this[at].isHighSurrogate() && at + 1 < length && this[at + 1].isLowSurrogate()
        if (isPair) made.append(this[at]).append(this[at + 1])
        else made.append(if (this[at].isSurrogate()) '\uFFFD' else this[at])
        at += if (isPair) 2 else 1
    }
    return made.toString()
}

/** Null unless all of it is valid UTF-8. */
fun ByteArray.textOrNull(): String? = runCatching { decodeToString(throwOnInvalidSequence = true) }.getOrNull()
