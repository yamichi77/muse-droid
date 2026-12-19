package io.github.yamichi77.musedroid

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Only finished UTF-8 notes are visible to either the dashboard or the command API. */
internal class SharedNotes(private val directory: File) {
    class Rejected(message: String) : IOException(message)

    private companion object {
        val namePattern = Regex("""[\p{L}\p{N} _-]{1,52}\.txt""")
        // A stopped bridge may still be unwinding an interrupted write during a restart.
        val createLock = Any()
    }

    private fun target(name: String): File {
        if (!namePattern.matches(name)) throw Rejected("invalid txt filename")
        return File(directory, name)
    }

    fun names(): List<String> {
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: throw IOException("cannot list notes")
        return files.filter { namePattern.matches(it.name) && it.isFile }.map { it.name }.sorted()
    }

    fun read(name: String): String {
        val file = target(name)
        if (!file.isFile || file.length() > 16384) throw Rejected("unknown or oversized note")
        return file.readText()
    }

    fun create(name: String, text: String, beforePublish: () -> Unit) = synchronized(createLock) {
        val file = target(name)
        if (text.isBlank() || text.codePointCount(0, text.length) > 4000) throw Rejected("invalid note text")
        if (file.exists() || names().size >= 60) throw Rejected("already exists or notebook full")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot open notebook")
        // Reuse a private staging name if the process died mid-write. A same-directory
        // move publishes the complete file without allowing an existing note to be replaced.
        val pending = File(directory, ".writing")
        try {
            pending.outputStream().use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            beforePublish()
            Files.move(pending.toPath(), file.toPath())
            Unit
        } finally {
            pending.delete()
        }
    }
}
