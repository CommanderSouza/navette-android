package local.navette.sync

import java.io.File
import java.net.Socket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The sync engine against tests/webdav_server.py, the same server the desktop app tests with. */
class WebDavTest {
    private val root = Files.createTempDirectory("navette-webdav").toFile()
    private val served = File(root, "server").apply { mkdirs() }
    private val port = 18790
    private val server: Process = ProcessBuilder(
        "python3", File(System.getProperty("user.dir"), "../tests/webdav_server.py").canonicalPath,
        served.path, port.toString(), "remote.php/dav/files/me",
    ).redirectErrorStream(true).redirectOutput(File(root, "server.log")).start()

    init {
        repeat(50) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return@repeat
            Thread.sleep(100)
        }
    }

    @AfterTest
    fun cleanUp() {
        server.destroy()
        server.waitFor()
        root.deleteRecursively()
    }

    @Test
    fun syncsWithAServer() {
        val vault = File(root, "vault")
        val state = File(root, "state")
        val include: Filter = { included(it, hidden = false, ignore = emptyList()) }
        fun dav() = WebDav("http://127.0.0.1:$port/remote.php/dav/files/me/Notes", "me", "secret", include)
            .apply { useListingCache(File(state, "listing.json"), "visible") }
        File(served, "Notes/Sub folder").mkdirs()
        File(served, "Notes/Sub folder/Ça va.md").writeText("server\n")
        File(vault, "Deep/Down").mkdirs()
        File(vault, "Deep/Down/here #1.txt").writeText("local\n")

        dav().check()
        assertEquals(listOf("Sub folder"), dav().folders(""))
        var report = run(vault, state, dav(), Options(include))
        assertEquals("", report.error)
        assertEquals(1, report.uploaded)
        assertEquals(1, report.downloaded)
        assertEquals("server\n", File(vault, "Sub folder/Ça va.md").readText())
        assertEquals("local\n", File(served, "Notes/Deep/Down/here #1.txt").readText())

        report = run(vault, state, dav(), Options(include))
        assertTrue(report.error.isEmpty() && report.events.isEmpty(), "quiet second run")

        File(vault, "Sub folder/Ça va.md").writeText("one\ntwo\nthree\n")
        run(vault, state, dav(), Options(include))
        File(vault, "Sub folder/Ça va.md").writeText("ONE\ntwo\nthree\n")
        Thread.sleep(20) // a new mtime, so a new ETag on the server
        File(served, "Notes/Sub folder/Ça va.md").writeText("one\ntwo\nTHREE\n")
        report = run(vault, state, dav(), Options(include))
        assertEquals(1, report.merged, report.error)
        assertEquals("ONE\ntwo\nTHREE\n", File(served, "Notes/Sub folder/Ça va.md").readText())

        // A big file reports its bytes while it moves, up to its full size.
        val big = File(vault, "big.bin").apply { writeBytes(ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }) }
        val seen = mutableListOf<Long>()
        report = run(vault, state, dav(), Options(include, progress = { if (it.size > 0) seen += it.bytes }))
        assertEquals(1, report.uploaded, report.error)
        assertTrue(seen.size >= 3 && seen.last() == big.length(), "byte progress: $seen")
        assertEquals(big.length(), File(served, "Notes/big.bin").length())

        File(served, "Notes/Deep/Down/here #1.txt").delete()
        report = run(vault, state, dav(), Options(include))
        assertTrue(report.deletedHere == 1 && !File(vault, "Deep/Down/here #1.txt").exists(), "deleted on the server")

        // A folder deleted here goes on the server too; one holding a file left out here stays.
        File(vault, "Gone/Deep").mkdirs()
        File(vault, "Gone/Deep/a.md").writeText("a\n")
        File(vault, "Held").mkdirs()
        File(vault, "Held/b.md").writeText("b\n")
        run(vault, state, dav(), Options(include))
        File(served, "Notes/Held/.hidden").writeText("left out here\n")
        File(vault, "Gone").deleteRecursively()
        File(vault, "Held").deleteRecursively()
        report = run(vault, state, dav(), Options(include))
        assertEquals("", report.error)
        assertTrue(!File(served, "Notes/Gone").exists(), "a folder deleted here is deleted on the server")
        assertTrue(File(served, "Notes/Held/.hidden").exists() && !File(served, "Notes/Held/b.md").exists(),
            "a folder with a file left out here stays on the server")
    }

    @Test
    fun aNewIgnoreRuleDeletesNothing() {
        val vault = File(root, "vault")
        val state = File(root, "state")
        fun dav(ignore: List<String>) = WebDav("http://127.0.0.1:$port/remote.php/dav/files/me/Notes", "me", "secret",
            { included(it, false, ignore) }).apply { useListingCache(File(state, "listing.json"), ignore.joinToString("\n")) }
        File(served, "Notes/Sub").mkdirs()
        File(vault, "Sub").mkdirs()
        File(vault, "Sub/keep.md").writeText("keep\n")
        File(vault, "Sub/scratch.tmp").writeText("scratch\n")
        File(vault, "top.md").writeText("top\n")
        run(vault, state, dav(emptyList()), Options({ included(it, false, emptyList()) }))
        run(vault, state, dav(emptyList()), Options({ included(it, false, emptyList()) })) // the listing is cached
        File(vault, "Sub/scratch.tmp").delete()
        val ignore = listOf("*.tmp")
        val report = run(vault, state, dav(ignore), Options({ included(it, false, ignore) }))
        assertEquals("", report.error)
        assertTrue(File(served, "Notes/Sub/scratch.tmp").exists(), "an ignored file stays on the server")
    }
}
