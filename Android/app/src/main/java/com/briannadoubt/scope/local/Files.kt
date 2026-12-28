package com.briannadoubt.scope.local

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Writes a whole file that is really on the disk, or none of it. */
internal fun File.writeWhole(bytes: ByteArray) {
    val unfinished = File("$path.part")
    FileOutputStream(unfinished).use {
        it.write(bytes)
        it.fd.sync()
    }
    Files.move(unfinished.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE)
    // The new name has to survive the power going out too.
    FileChannel.open(absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
}
