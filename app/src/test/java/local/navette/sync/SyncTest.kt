package local.navette.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The desktop app's tests/sync.cpp, ported. */
class SyncTest {
    private val root = Files.createTempDirectory("navette-sync").toFile()
    private val vault = File(root, "vault")
    private val state = File(root, "state")
    private val visible: Filter = { included(it, hidden = false, ignore = emptyList()) }
    private val options = Options(include = visible)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    /** A server in memory: each write gets a new ETag. */
    private class MemoryRemote(val include: Filter) : Remote {
        val files = sortedMapOf<String, Pair<String, String>>() // path -> data, etag
        private var next = 1
        fun set(path: String, data: String) { files[path] = data to "e${next++}" }
        override fun list() = files.filter { include(it.key) }.map { RemoteFile(it.key, it.value.second, it.value.first.length.toLong()) }
        override fun get(path: String) = files.getValue(path).let { it.first.toByteArray() to it.second }
        override fun put(path: String, data: ByteArray, ifMatch: String): String {
            val current = files[path]
            if (if (ifMatch.isEmpty()) current != null else current?.second != ifMatch) throw IOException("precondition failed")
            set(path, data.toString(Charsets.UTF_8))
            return files.getValue(path).second
        }
        override fun remove(path: String, ifMatch: String) { files.remove(path) }
    }

    private fun write(path: String, text: String) = File(vault, path).apply { parentFile?.mkdirs(); writeText(text) }
    private fun read(path: String) = File(vault, path).readText()

    @Test
    fun mergesLines() {
        assertEquals("A\nb\nC\n", merge3("a\nb\nc\n", "A\nb\nc\n", "a\nb\nC\n"))
        assertNull(merge3("a\nb\n", "x\nb\n", "y\nb\n"))
        assertEquals("a\nb\n", merge3("a\n", "a\nb\n", "a\nb\n"))
        assertEquals("remote\na\nb\nlocal\n", merge3("a\nb\n", "a\nb\nlocal\n", "remote\na\nb\n"))
    }

    @Test
    fun namesConflictCopies() {
        val now = LocalDateTime.of(2026, 12, 6, 9, 5)
        assertEquals("a/Here (conflict 2026-12-06 0905).md", conflictName("a/Here.md", now))
        assertEquals("a.b/README (conflict 2026-12-06 0905)", conflictName("a.b/README", now))
    }

    @Test
    fun filtersLikeTheDesktop() {
        assertFalse(included(".obsidian/", false, emptyList()))
        assertTrue(included(".obsidian/", true, emptyList()))
        assertFalse(included("a/b.md~", false, emptyList()))
        assertFalse(included("big.iso.navette.part", false, emptyList()))
        assertFalse(included("x/node_modules/", false, listOf("node_modules")))
        assertFalse(included("notes/draft.tmp", false, listOf("*.tmp")))
        assertFalse(included("Photos/2026/a.jpg", false, listOf("Photos/2026/*")))
        assertTrue(included("Photos/2025/a.jpg", false, listOf("Photos/2026/*")))
    }

    @Test
    fun aStaleCopyNeverWinsOnTheFirstSync() {
        val remote = MemoryRemote(visible)
        write("Note.md", "old copy\n")
        remote.set("Note.md", "newer on the server\n")
        val report = run(vault, state, remote, options)
        assertEquals(1, report.conflicts)
        assertEquals("newer on the server\n", read("Note.md"), "the server's version stays the file")
        assertEquals("newer on the server\n", remote.files.getValue("Note.md").first, "and is not replaced")
        val copy = vault.list()!!.single { it.startsWith("Note (conflict ") }
        assertEquals("old copy\n", read(copy), "this device's version is kept beside it")
        run(vault, state, remote, options)
        assertTrue(remote.files.keys.any { it.startsWith("Note (conflict ") }, "the copy goes up next time")
    }

    @Test
    fun syncsBothWays() {
        val remote = MemoryRemote(visible)
        write("Here.md", "local\n")
        write(".obsidian/app.json", "{}")
        remote.set("Folder/There.md", "remote\n")

        var report = run(vault, state, remote, options)
        assertTrue(report.error.isEmpty() && report.uploaded == 1 && report.downloaded == 1, "first sync both ways")
        assertEquals(2, report.events.size, "each file action is reported")
        assertTrue(read("Folder/There.md") == "remote\n" && "Here.md" in remote.files, "files arrived")
        assertFalse(".obsidian/app.json" in remote.files, "config stays local")

        report = run(vault, state, remote, options)
        assertTrue(report.uploaded == 0 && report.downloaded == 0 && report.error.isEmpty(), "nothing to do twice")

        write("Here.md", "local edited\n")
        remote.set("Folder/There.md", "remote edited\n")
        report = run(vault, state, remote, options)
        assertTrue(report.uploaded == 1 && report.downloaded == 1, "each side's change crosses")
        assertEquals("local edited\n", remote.files.getValue("Here.md").first)
        assertEquals("remote edited\n", read("Folder/There.md"))

        write("Here.md", "line one\nline two\nline three\n")
        run(vault, state, remote, options)
        write("Here.md", "LINE ONE\nline two\nline three\n")
        remote.set("Here.md", "line one\nline two\nLINE THREE\n")
        report = run(vault, state, remote, options)
        assertEquals(1, report.merged, "both edited: merged")
        assertEquals("LINE ONE\nline two\nLINE THREE\n", read("Here.md"))
        assertEquals("LINE ONE\nline two\nLINE THREE\n", remote.files.getValue("Here.md").first)

        write("Here.md", "mine\nline two\nLINE THREE\n")
        remote.set("Here.md", "theirs\nline two\nLINE THREE\n")
        report = run(vault, state, remote, options)
        val copy = vault.list()!!.any { it.startsWith("Here (conflict ") }
        assertTrue(report.conflicts == 1 && copy && read("Here.md").startsWith("mine"), "conflict keeps both")
        run(vault, state, remote, options) // the conflict copy goes up

        File(vault, "Folder/There.md").delete()
        report = run(vault, state, remote, options)
        assertTrue(report.deletedThere == 1 && "Folder/There.md" !in remote.files, "deleted here, deleted there")

        val trash = File(root, "trash")
        remote.files.remove("Here.md")
        report = run(vault, state, remote, Options(include = visible, trash = { file, path ->
            File(trash, path).let { it.parentFile?.mkdirs(); file.renameTo(it) }
        }))
        assertTrue(report.deletedHere == 1 && !File(vault, "Here.md").exists(), "deleted there, deleted here")
        assertTrue(File(trash, "Here.md").exists(), "into the trash")
        assertEquals(Event.Kind.DeletedHere, report.events.last().kind, "deletion is reported")

        for (i in 0 until 10) write("n$i.md", "x\n")
        run(vault, state, remote, options)
        remote.files.clear()
        report = run(vault, state, remote, options)
        assertTrue(report.massDelete && File(vault, "n0.md").exists(), "mass delete stops")
        // The ten notes and the conflict copy from above.
        report = run(vault, state, remote, Options(include = visible, allowMassDelete = true, dryRun = true))
        assertTrue(report.deletedHere == 11 && File(vault, "n0.md").exists(), "dry run changes nothing")
        report = run(vault, state, remote, Options(include = visible, allowMassDelete = true))
        assertTrue(report.deletedHere == 11 && !File(vault, "n0.md").exists(), "forced")
    }
}
