package com.briannadoubt.scope.store

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant

/**
 * The last loaded copy of each board, kept so it can be read without a connection.
 * It is only ever shown, never edited or sent back: the hub's copy is the real one.
 */
class BoardCache(private val root: File) {
    data class Copy(val text: String, val savedAt: Instant)

    fun save(text: String, name: String, hub: String) {
        try {
            val file = file(name, hub)
            file.parentFile?.mkdirs()
            // Write beside it first, so being killed halfway can't leave half a board.
            val partial = File(file.path + ".partial")
            partial.writeText(text)
            partial.renameTo(file)
        } catch (_: IOException) {
            // Reading offline is a convenience; failing to save must not break the board.
        }
    }

    fun load(name: String, hub: String): Copy? = try {
        file(name, hub).takeIf { it.exists() }?.let { Copy(it.readText(), Instant.ofEpochMilli(it.lastModified())) }
    } catch (_: IOException) {
        null
    }

    fun clear() {
        root.deleteRecursively()
    }

    private fun file(name: String, hub: String) = File(File(root, hash(hub)), hash(name) + ".json")

    private fun hash(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
}
