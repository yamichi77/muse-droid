package io.github.yamichi77.musedroid

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedNotesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancelledSaveLeavesNoEmptyNoteOrSlot() {
        val dir = folder.newFolder("shared_notes")
        val notes = SharedNotes(dir)
        File(dir, ".writing").writeText("unfinished")
        assertTrue(notes.names().isEmpty())
        val name = "日本語_1.txt"
        assertThrows(InterruptedException::class.java) {
            notes.create(name, "cancel") {
                assertTrue(notes.names().isEmpty())
                throw InterruptedException()
            }
        }
        assertFalse(File(dir, name).exists())
        val text = "🌕".repeat(4000)
        notes.create(name, text) {}
        assertEquals(text, notes.read(name))
        assertEquals(listOf(name), notes.names())
    }

    @Test fun competingWritersCannotReplaceEachOther() {
        val dir = folder.newFolder("shared_notes")
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writes = listOf("first", "second").map { content ->
                pool.submit<String?> {
                    gate.await()
                    try {
                        SharedNotes(dir).create("note.txt", content) {}
                        content
                    } catch (_: SharedNotes.Rejected) { null }
                }
            }
            gate.countDown()
            val only = writes.mapNotNull { it.get(5, TimeUnit.SECONDS) }.single()
            assertEquals(only, SharedNotes(dir).read("note.txt"))
        } finally { pool.shutdownNow() }
    }

    @Test fun oldNotesCountButNonNotesStayPrivate() {
        val dir = folder.newFolder("shared_notes")
        val notes = SharedNotes(dir)
        File(dir, "other").writeText("ignore")
        File(dir, "sub.txt").mkdir()
        repeat(59) { File(dir, "$it.txt").writeText("legacy") }
        assertThrows(SharedNotes.Rejected::class.java) { notes.read("../other") }
        assertThrows(SharedNotes.Rejected::class.java) { notes.create("1.txt", "duplicate") {} }
        assertThrows(SharedNotes.Rejected::class.java) { notes.create("60.txt", "x".repeat(4001)) {} }
        notes.create("60.txt", "ok") {}
        assertEquals(60, notes.names().size)
        assertEquals("legacy", notes.read("1.txt"))
        assertThrows(SharedNotes.Rejected::class.java) { notes.create("61.txt", "full") {} }
    }
}
