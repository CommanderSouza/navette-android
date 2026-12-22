package local.navette.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        var during: (() -> Unit)? = null // runs inside each transfer, like an edit made meanwhile
        val removedFolders = mutableListOf<String>()
        fun set(path: String, data: String) { files[path] = data to "e${next++}" }
        override fun list() = files.filter { include(it.key) }.map { RemoteFile(it.key, it.value.second, it.value.first.length.toLong()) }
        override fun get(path: String): Pair<ByteArray, String> {
            during?.invoke()
            return files.getValue(path).let { it.first.toByteArray() to it.second }
        }
        override fun put(path: String, data: ByteArray, ifMatch: String): String {
            val current = files[path]
            if (if (ifMatch.isEmpty()) current != null else current?.second != ifMatch) throw IOException("precondition failed")
            set(path, data.toString(Charsets.UTF_8))
            during?.invoke()
            return files.getValue(path).second
        }
        override fun remove(path: String, ifMatch: String) { files.remove(path) }
        override fun removeFolder(path: String): Boolean {
            if (files.keys.any { it.startsWith("$path/") }) return false // hidden files count: they are on the server
            removedFolders += path
            return true
        }
    }

    private val everything: Filter = { true }

    private var clock = 1_700_000_000_000

    /** Each write a second later: two in one clock tick with equal sizes would look like no change. */
    private fun write(path: String, text: String) =
        File(vault, path).apply { parentFile?.mkdirs(); writeText(text); clock += 1000; setLastModified(clock) }
    private fun read(path: String) = File(vault, path).readText()
    private fun write(file: File, text: String) = file.apply { parentFile?.mkdirs(); writeText(text) }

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
        assertEquals("a/Here (conflict 2026-12-06 0905).md", conflictName("a/Here.md", now = now))
        assertEquals("a.b/README (conflict 2026-12-06 0905)", conflictName("a.b/README", now = now))
        assertEquals("a/Here (conflict 2026-12-06 0905 2).md", conflictName("a/Here.md", 2, now))
    }

    @Test
    fun knowsConflictCopiesByName() {
        assertEquals("Folder/Note.md", conflictOriginal("Folder/Note (conflict 2026-12-19 1530).md"))
        assertEquals("README", conflictOriginal("README (conflict 2026-12-19 1530 2)"))
        assertEquals("a.tar.gz", conflictOriginal("a.tar (conflict 2026-12-19 1530).gz"))
        assertEquals("x/Some file.txt", conflictOriginal(conflictName("x/Some file.txt", 3)))
        for (name in listOf("Note.md", "Note (conflict soon).md", " (conflict 2026-12-19 1530).md",
                "a (conflict 2026-12-19 1530)/b.md", "Note (conflict 2026-12-19 1530)x.md")) {
            assertNull(conflictOriginal(name), name)
        }
    }

    @Test
    fun refusesNamesLeavingTheFolder() {
        assertTrue(safePath("a.md") && safePath("Folder/Sub/b.md") && safePath("..hidden/x"))
        for (name in listOf("../x", "a/../../x", "/etc/passwd", "a//b", "a/./b", "")) assertFalse(safePath(name), name)
        File(vault, "inside").mkdirs()
        val remote = MemoryRemote(everything)
        remote.set("../escaped.md", "no\n")
        remote.set("ok.md", "yes\n")
        run(File(vault, "inside"), state, remote, Options(include = everything))
        assertFalse(File(vault, "escaped.md").exists(), "no file written outside the folder")
        assertTrue(File(vault, "inside/ok.md").exists())
    }

    @Test
    fun mergesLongFilesWithinMemory() {
        val base = (0 until 60000).joinToString("") { "line $it\n" }
        assertEquals("top\n" + base + "bottom\n", merge3(base, "top\n$base", base + "bottom\n"), "a long file merges")
        val scrambled = (0 until 60000).joinToString("") { "other $it\n" }
        assertNull(merge3(base, scrambled, "x\n$base"), "a long file rewritten whole is kept twice, not merged")
    }

    @Test
    fun anEmptiedOrMissingFolderDeletesNothing() {
        val remote = MemoryRemote(visible)
        write("a.md", "a\n")
        write("b.md", "b\n")
        run(vault, state, remote, options)
        File(vault, "a.md").delete()
        File(vault, "b.md").delete()
        var report = run(vault, state, remote, options)
        assertTrue(report.error.isNotEmpty() && remote.files.size == 2, "an emptied folder deletes nothing on the server")
        vault.deleteRecursively()
        report = run(vault, state, remote, options)
        assertTrue(report.error.isNotEmpty() && remote.files.size == 2, "a missing folder deletes nothing on the server")
    }

    @Test
    fun keepsEditsMadeDuringASync() {
        val remote = MemoryRemote(visible)
        write("Note.md", "one\n")
        run(vault, state, remote, options)
        remote.set("Note.md", "server edit\n")
        remote.during = { write("Note.md", "typed meanwhile\n") }
        val report = run(vault, state, remote, options)
        remote.during = null
        assertTrue(read("Note.md") == "typed meanwhile\n" && report.error.isNotEmpty(), "a download never replaces an edit made meanwhile")
        run(vault, state, remote, options) // both changed: kept side by side
        write("Other.md", "first\n")
        remote.during = { write("Other.md", "second, longer\n") }
        run(vault, state, remote, options)
        remote.during = null
        run(vault, state, remote, options)
        assertEquals("second, longer\n", remote.files.getValue("Other.md").first, "an edit made during an upload goes up next time")
    }

    @Test
    fun keepsEveryConflictCopyAndEmptiesFolders() {
        val remote = MemoryRemote(visible)
        write("Folder/Gone.md", "gone\n")
        write("Folder/Sub/Gone too.md", "gone\n")
        write("Keep.md", "keep\n")
        run(vault, state, remote, options)
        for (text in listOf("1", "2")) {
            write("Keep.md", "mine $text\n")
            remote.set("Keep.md", "theirs $text\n")
            run(vault, state, remote, options)
        }
        assertEquals(2, vault.list()!!.count { it.startsWith("Keep (conflict ") }, "each conflict keeps its own copy")
        remote.files.remove("Folder/Sub/Gone too.md")
        run(vault, state, remote, options)
        assertTrue(!File(vault, "Folder/Sub").exists() && File(vault, "Folder").exists(), "a folder emptied on the server goes")
    }

    @Test
    fun anotherServerStartsOver() {
        val first = MemoryRemote(visible)
        val second = MemoryRemote(visible)
        for (i in 0 until 8) write("$i.md", "x\n")
        run(vault, state, first, Options(include = visible, identity = "vault\nhttps://one.example/dav"))
        val report = run(vault, state, second, Options(include = visible, identity = "vault\nhttps://two.example/dav"))
        assertTrue(report.error.isEmpty() && report.deletedHere == 0 && File(vault, "0.md").exists() &&
            second.files.size == 8 && report.notices.isNotEmpty(), "another server: compared, not deleted")
    }

    @Test
    fun anUnreadableFolderIsLeftAlone() {
        val remote = MemoryRemote(visible)
        for (i in 0 until 3) write("Open/$i.md", "x\n")
        write("Closed/secret.md", "s\n")
        run(vault, state, remote, options)
        val closed = File(vault, "Closed")
        closed.setReadable(false)
        closed.setExecutable(false)
        val report = try { run(vault, state, remote, options) } finally { closed.setReadable(true); closed.setExecutable(true) }
        assertTrue("Closed/secret.md" in remote.files && report.error.isNotEmpty() && report.deletedThere == 0,
            "an unreadable folder's files stay on the server")
    }

    @Test
    fun rulesNeverDeleteOnTheServer() {
        val remote = MemoryRemote(everything)
        write(".config/app.json", "{}")
        write("Note.md", "n\n")
        run(vault, state, remote, Options(include = everything))
        run(vault, state, remote, options)
        File(vault, ".config").deleteRecursively()
        val report = run(vault, state, remote, options)
        assertTrue(".config/app.json" in remote.files && report.deletedThere == 0 && report.error.isEmpty(),
            "a file the rules now leave out stays on the server")
    }

    @Test
    fun deletesFoldersDeletedHere() {
        val remote = MemoryRemote(visible)
        for (name in listOf("Keep.md", "Other.md", "Gone/a.md", "Gone/Sub/b.md", "Held/c.md")) write(name, "x\n")
        remote.set("Held/.hidden", "h\n")
        run(vault, state, remote, options)
        File(vault, "Gone").deleteRecursively()
        File(vault, "Held").deleteRecursively()
        var report = run(vault, state, remote, Options(include = visible, dryRun = true))
        assertTrue("Gone/a.md" in remote.files && remote.removedFolders.isEmpty() && report.events.count { it.path == "Gone/" } == 1,
            "a dry run names the folder it would delete")
        report = run(vault, state, remote, options)
        assertTrue(report.error.isEmpty() && report.deletedThere == 3 && "Gone/a.md" !in remote.files, report.error)
        assertEquals(listOf("Gone/Sub", "Gone"), remote.removedFolders, "a folder deleted here goes on the server, deepest first")
        assertTrue("Held/.hidden" in remote.files && report.events.none { it.path == "Held/" },
            "a folder still holding a file left out here stays on the server")
        File(vault, "Keep.md").delete()
        write("Kept/d.md", "d\n")
        run(vault, state, remote, options)
        File(vault, "Kept/d.md").delete()
        remote.removedFolders.clear()
        run(vault, state, remote, options)
        assertTrue(remote.removedFolders.isEmpty() && "Kept/d.md" !in remote.files, "a folder still here is not deleted")
    }

    @Test
    fun skipsSymbolicLinks() {
        val remote = MemoryRemote(visible)
        val outside = File(root, "outside")
        write(File(outside, "target.md"), "outside\n")
        write("Was.md", "was\n")
        write("Note.md", "n\n")
        Files.createSymbolicLink(File(vault, "Away").toPath(), outside.toPath())
        Files.createSymbolicLink(File(vault, "link.md").toPath(), File(outside, "target.md").toPath())
        var report = run(vault, state, remote, options)
        assertTrue(report.error.isEmpty() && report.links == listOf("Away", "link.md") && "link.md" !in remote.files &&
            "Away/target.md" !in remote.files, "links are listed and not uploaded")
        remote.set("Away/new.md", "through the link\n")
        remote.set("link.md", "over the link\n")
        run(vault, state, remote, options)
        assertTrue(!File(outside, "new.md").exists() && File(outside, "target.md").readText() == "outside\n" &&
            Files.isSymbolicLink(File(vault, "link.md").toPath()), "nothing is written through a link")
        File(vault, "Was.md").delete()
        Files.createSymbolicLink(File(vault, "Was.md").toPath(), File(outside, "target.md").toPath())
        run(vault, state, remote, options)
        assertTrue("Was.md" in remote.files, "a file replaced by a link is not deleted on the server")
        remote.files.remove("Was.md")
        report = run(vault, state, remote, options)
        assertTrue(Files.isSymbolicLink(File(vault, "Was.md").toPath()) && File(outside, "target.md").readText() == "outside\n",
            "a link's target is never deleted")
        assertTrue(conflicts(vault, visible).isEmpty(), "no conflicts through links")
    }

    @Test
    fun listsAndSettlesConflicts() {
        write("Note.md", "mine\n")
        write("Note (conflict 2026-12-19 1530).md", "theirs\n")
        write("Sub/Plan.txt", "plan\n")
        write("Sub/Plan (conflict 2026-12-19 1530 2).txt", "other plan\n")
        write(".hidden/x (conflict 2026-12-19 1530).md", "left out\n")
        val found = conflicts(vault, visible)
        assertEquals(listOf(Conflict("Note (conflict 2026-12-19 1530).md", "Note.md"),
            Conflict("Sub/Plan (conflict 2026-12-19 1530 2).txt", "Sub/Plan.txt")), found)
        val trash = File(root, "trash")
        val toTrash: (File, String) -> Boolean = { file, path -> File(trash, path).let { it.parentFile?.mkdirs(); file.renameTo(it) } }
        resolveConflict(vault, found[0], useCopy = true, trash = toTrash)
        assertTrue(read("Note.md") == "theirs\n" && !File(vault, found[0].copy).exists() &&
            File(trash, "Note.md").readText() == "mine\n", "the copy takes the file's place, which goes to the trash")
        resolveConflict(vault, found[1], useCopy = false, trash = toTrash)
        assertTrue(read("Sub/Plan.txt") == "plan\n" && !File(vault, found[1].copy).exists(), "the file is kept, the copy goes")
        assertFailsWith<IOException>("only conflict copies inside the folder are settled") {
            resolveConflict(vault, Conflict("../x (conflict 2026-12-19 1530).md", "../x.md"), true, null)
        }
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
        assertTrue(remote.files.keys.any { it.startsWith("Note (conflict ") }, "the copy goes up, to be settled on any device")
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

    /** An edit of the same length whose file keeps its old modification time is still seen. */
    @Test fun editWithAnOldDateSyncs() {
        val remote = MemoryRemote(visible)
        write("fixed.csv", "Oven,2027-01\n")
        run(vault, state, remote, options)
        run(vault, state, remote, options)
        val file = File(vault, "fixed.csv")
        val time = file.lastModified()
        write("fixed.csv.new", "Oven,2026-12\n")
        File(vault, "fixed.csv.new").renameTo(file)
        file.setLastModified(time)
        val report = run(vault, state, remote, options)
        assertTrue(report.uploaded == 1 && remote.files.getValue("fixed.csv").first == "Oven,2026-12\n", "an edit with an old date syncs")
    }

    /** Many deletions wait, and everything else syncs meanwhile. */
    @Test fun deletionsWaitWhileTheRestSyncs() {
        val remote = MemoryRemote(visible)
        for (i in 0 until 12) write("n$i.md", "x\n")
        run(vault, state, remote, options)
        for (i in 0 until 6) remote.files.remove("n$i.md")
        write("n11.md", "edited\n")
        remote.set("n10.md", "from there\n")
        var report = run(vault, state, remote, options)
        assertTrue(report.massDelete && report.error.isNotEmpty() && report.deletedHere == 0 && File(vault, "n0.md").exists(), "deletions wait")
        assertTrue(report.uploaded == 1 && report.downloaded == 1, "edits sync while deletions wait")
        for (i in 0 until 40) write("m$i.md", "x\n")
        report = run(vault, state, remote, options)
        assertTrue(report.uploaded == 40 && report.deletedHere == 0, "new files sync, and the deletions still wait")
        report = run(vault, state, remote, options)
        assertTrue(report.massDelete && report.deletedHere == 0, "a smaller share does not let them through")
        report = run(vault, state, remote, Options(include = visible, allowMassDelete = true))
        assertTrue(report.deletedHere == 6 && report.error.isEmpty() && !File(vault, "n0.md").exists(), "forced, they go")
    }
}
