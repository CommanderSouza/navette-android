// Two-way sync of a local folder with a WebDAV folder, ported from the desktop Navette
// (src/sync.cpp). Each file is compared by its SHA-256 hash here and its ETag on the server
// against the last sync; text changed on both sides is merged line by line, otherwise both
// versions are kept. Keep the rules in step with the desktop app.
package local.navette.sync

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Which relative paths take part ('/' separators). Folders are offered with a trailing '/'. */
typealias Filter = (String) -> Boolean

data class RemoteFile(val path: String, val etag: String, val size: Long)

/** The server side. Methods throw [IOException] on failure. */
interface Remote {
    fun list(): List<RemoteFile>
    /** Returns the data and its ETag. */
    fun get(path: String): Pair<ByteArray, String>
    /** Creates or replaces a file and returns its new ETag; empty [ifMatch] means create only. */
    fun put(path: String, data: ByteArray, ifMatch: String): String
    fun remove(path: String, ifMatch: String)
    /**
     * Deletes the folder [path] only while it holds nothing at all on the server (files the
     * pair's rules leave out count too); returns whether it is gone.
     */
    fun removeFolder(path: String): Boolean
    /**
     * Streamed transfers, for files of any size. They return the new ETag and report the bytes
     * moved so far to [onBytes].
     */
    fun getFile(path: String, target: File, onBytes: (Long) -> Unit = {}): String {
        val (data, etag) = get(path)
        writeFile(target, data)
        onBytes(data.size.toLong())
        return etag
    }
    fun putFile(path: String, source: File, ifMatch: String, onBytes: (Long) -> Unit = {}): String =
        put(path, source.readBytes(), ifMatch).also { onBytes(source.length()) }
}

/** One file action, for the log. */
data class Event(val kind: Kind, val path: String, val detail: String = "", val created: Boolean = false) {
    enum class Kind(val label: String) {
        Upload("upload"), Download("download"), DeletedHere("deleted-here"), DeletedThere("deleted-there"),
        Merged("merged"), Conflict("conflict"), Error("error"),
        Info("info"); // in the log only: a symbolic link left out, a notice

        companion object {
            fun of(label: String) = entries.firstOrNull { it.label == label } ?: Error
        }
    }
}

/** Where a run is: listing both sides, then file [done] of [total]. */
data class Progress(
    val phase: Phase = Phase.Listing,
    val done: Int = 0,
    val total: Int = 0,
    val path: String = "",
    val event: Event? = null,
    val bytes: Long = 0, // of the file being moved now
    val size: Long = 0,
    val action: Action = Action.None, // what is being done to it
) {
    enum class Action { None, Comparing, Downloading, Uploading, Merging, Deleting }
    enum class Phase { Listing, Working, Done }
}

class Report {
    var uploaded = 0
    var downloaded = 0
    var deletedHere = 0
    var deletedThere = 0
    var merged = 0
    var conflicts = 0
    val events = mutableListOf<Event>()
    val notices = mutableListOf<String>() // worth a line in the log, not errors
    val links = mutableListOf<String>() // symbolic links here, never followed or synced
    var error = "" // empty on success
    var massDelete = false // deletions wait for a forced sync (see allowMassDelete)
}

class Options(
    val include: Filter,
    val allowMassDelete: Boolean = false, // otherwise over a quarter of the files (and over 5) waits, an emptied side stops the run
    val trash: ((File, String) -> Boolean)? = null, // moves a file deleted on the server somewhere safe
    val dryRun: Boolean = false,
    // What the state belongs to (the local folder and the server's address): when it changes,
    // the old state is dropped and the run starts over, comparing files without deleting any.
    val identity: String = "",
    val progress: ((Progress) -> Unit)? = null,
)

private const val TEXT_LIMIT = 2L * 1024 * 1024 // bigger files are never merged, so no base copy

internal fun writeFile(file: File, data: ByteArray) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, ".${file.name}.navette.tmp")
    temp.outputStream().use { it.write(data); it.fd.sync() }
    if (!temp.renameTo(file)) {
        temp.delete()
        throw IOException("could not write ${file.path}")
    }
}

private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

fun sha256(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

/** SHA-256 of a file read in pieces, so a large file never sits in memory. */
fun sha256File(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return hex(digest.digest())
}

/** Text worth merging line by line: valid UTF-8, no NUL bytes, not huge. */
internal fun mergeable(data: ByteArray): Boolean {
    if (data.size > TEXT_LIMIT || data.contains(0)) return false
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data))
        true
    } catch (_: CharacterCodingException) {
        false
    }
}

private fun lines(text: String): List<String> {
    val out = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        val end = text.indexOf('\n', start)
        if (end < 0) {
            out += text.substring(start)
            break
        }
        out += text.substring(start, end + 1) // keep the newline
        start = end + 1
    }
    return out
}

/**
 * For each base line, the index of the line it matches in [other] (longest common subsequence),
 * or -1. Lines shared at the start and the end are matched directly; null when the part in
 * between is too large to compare in reasonable memory, so the caller keeps both versions.
 */
private fun matchLines(base: List<String>, other: List<String>): IntArray? {
    val match = IntArray(base.size) { -1 }
    var head = 0
    while (head < base.size && head < other.size && base[head] == other[head]) {
        match[head] = head
        head++
    }
    var tail = 0
    while (tail < base.size - head && tail < other.size - head && base[base.size - 1 - tail] == other[other.size - 1 - tail]) {
        match[base.size - 1 - tail] = other.size - 1 - tail
        tail++
    }
    val n = base.size - head - tail
    val m = other.size - head - tail
    if (n == 0 || m == 0) return match
    if ((n + 1).toLong() * (m + 1) > 16_000_000) return null // 64 MB of table
    val table = IntArray((n + 1) * (m + 1))
    fun at(i: Int, j: Int) = i * (m + 1) + j
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            table[at(i, j)] = if (base[head + i] == other[head + j]) table[at(i + 1, j + 1)] + 1
            else maxOf(table[at(i + 1, j)], table[at(i, j + 1)])
        }
    }
    var i = 0
    var j = 0
    while (i < n && j < m) {
        if (base[head + i] == other[head + j]) {
            match[head + i] = head + j
            i++
            j++
        } else if (table[at(i + 1, j)] >= table[at(i, j + 1)]) {
            i++
        } else {
            j++
        }
    }
    return match
}

/** Three-way line merge; null when both sides changed the same lines differently. */
fun merge3(base: String, local: String, remote: String): String? {
    if (local == remote) return local
    if (local == base) return remote
    if (remote == base) return local
    val b = lines(base)
    val l = lines(local)
    val r = lines(remote)
    // Too large to compare line by line: both versions are kept.
    val ml = matchLines(b, l) ?: return null
    val mr = matchLines(b, r) ?: return null
    val out = StringBuilder()
    var i = 0
    var pl = 0
    var pr = 0
    fun join(v: List<String>, from: Int, to: Int) = v.subList(from, to).joinToString("")
    // Walk stable lines (unchanged on both sides); settle each chunk between them.
    while (true) {
        var next = i
        while (next < b.size && !(ml[next] >= pl && mr[next] >= pr)) next++
        val endL = if (next < b.size) ml[next] else l.size
        val endR = if (next < b.size) mr[next] else r.size
        val chunkB = join(b, i, next)
        val chunkL = join(l, pl, endL)
        val chunkR = join(r, pr, endR)
        when {
            chunkL == chunkB -> out.append(chunkR)
            chunkR == chunkB || chunkL == chunkR -> out.append(chunkL)
            else -> return null
        }
        if (next >= b.size) break
        out.append(b[next])
        i = next + 1
        pl = endL + 1
        pr = endR + 1
    }
    return out.toString()
}


/** "Folder/Note (conflict 2026-12-19 1530).md"; from [copy] 2 on, its number follows the time. */
fun conflictName(path: String, copy: Int = 1, now: LocalDateTime = LocalDateTime.now()): String {
    val stamp = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")) + if (copy > 1) " $copy" else ""
    val slash = path.lastIndexOf('/')
    val dot = path.lastIndexOf('.')
    if (dot < 0 || dot < slash) return "$path (conflict $stamp)"
    return "${path.substring(0, dot)} (conflict $stamp)${path.substring(dot)}"
}

private val CONFLICT = Regex(""" \(conflict \d{4}-\d{2}-\d{2} \d{4}(?: \d+)?\)""")

/**
 * The file a conflict copy belongs to: "Folder/Note.md" for the name above, or null when
 * [path] is not named like a conflict copy.
 */
fun conflictOriginal(path: String): String? {
    val nameStart = path.lastIndexOf('/') + 1
    val mark = path.lastIndexOf(" (conflict ")
    if (mark <= nameStart) return null
    val found = CONFLICT.matchAt(path, mark) ?: return null
    val rest = path.substring(found.range.last + 1)
    if (rest.isNotEmpty() && (!rest.startsWith('.') || rest.length == 1 || '/' in rest)) return null
    return path.substring(0, mark) + rest
}

/** A relative path from the server that stays inside the folder: no empty, "." or ".." parts. */
fun safePath(path: String): Boolean =
    path.isNotEmpty() && '\u0000' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

data class Conflict(val copy: String, val original: String)

/** The conflict copies waiting in [local] among the files [include] takes, sorted. */
fun conflicts(local: File, include: Filter): List<Conflict> {
    val out = mutableListOf<Conflict>()
    fun walk(folder: File, prefix: String) {
        for (child in folder.listFiles() ?: return) {
            val relative = prefix + child.name
            val attributes = attributesOf(child) ?: continue
            if (attributes.isDirectory && include("$relative/")) {
                walk(child, "$relative/")
            } else if (attributes.isRegularFile && include(relative)) {
                conflictOriginal(relative)?.let { out += Conflict(relative, it) }
            }
        }
    }
    walk(local, "")
    return out.sortedBy { it.copy }
}

/** What [file] is, without following a symbolic link; null when it cannot be told. */
private fun attributesOf(file: File): BasicFileAttributes? = try {
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: IOException) {
    null
}

/** Moves a file somewhere safe with [trash] (or deletes it without one); true when trashed. */
private fun discard(file: File, path: String, trash: ((File, String) -> Boolean)?): Boolean {
    val trashed = trash?.invoke(file, path) == true
    if (!trashed && file.exists() && !file.delete()) throw IOException("could not delete ${file.path}")
    return trashed
}

/**
 * Settles a conflict here (the next sync carries it to the server): [useCopy] false keeps the
 * file and the copy goes; true puts the copy in the file's place. What goes is moved with
 * [trash], or deleted without one.
 */
fun resolveConflict(local: File, conflict: Conflict, useCopy: Boolean, trash: ((File, String) -> Boolean)?) {
    if (!safePath(conflict.copy) || conflictOriginal(conflict.copy) != conflict.original) {
        throw IOException("“${conflict.copy}” is not a conflict copy")
    }
    val copy = File(local, conflict.copy)
    val original = File(local, conflict.original)
    if (attributesOf(copy)?.isRegularFile != true) throw IOException("“${conflict.copy}” is not here any more")
    if (!useCopy) {
        discard(copy, conflict.copy, trash)
        return
    }
    val there = attributesOf(original)
    if (there != null && !there.isRegularFile) throw IOException("“${conflict.original}” is not a file")
    if (there != null) discard(original, conflict.original, trash)
    if (!copy.renameTo(original)) throw IOException("could not write ${original.path}")
}

/** The sync state: per file, the hash and ETag both sides had after the last sync. */
private data class Entry(val hash: String, val etag: String, val size: Long = -1, val ctime: Long = 0)

/**
 * Size and change time of a file, (-1, 0) when it is not there. Not the modification time: some
 * phones keep the old one when an app saves by renaming a new file over the old, so an edit of
 * the same length would never be seen. The change time moves with every write and rename.
 */
private fun stamp(file: File): Pair<Long, Long> = try {
    changeTime(file)
} catch (_: IOException) {
    -1L to 0L
}

/** Size and change time in nanoseconds. The app sets Android's own call: Java's gives whole seconds there. */
var changeTime: (File) -> Pair<Long, Long> = { file ->
    val found = Files.readAttributes(file.toPath(), "unix:size,ctime")
    found["size"] as Long to (found["ctime"] as FileTime).to(TimeUnit.NANOSECONDS)
}

private fun entry(stamped: Pair<Long, Long>, hash: String, etag: String) = Entry(hash, etag, stamped.first, stamped.second)

/** The state, and what it was saved for (empty when an older Navette saved it). */
private fun loadState(file: File): Pair<MutableMap<String, Entry>, String> {
    val out = sortedMapOf<String, Entry>()
    if (!file.exists()) return out to ""
    val root = JSONObject(file.readText())
    val files = root.optJSONObject("files") ?: return out to root.optString("pair")
    for (path in files.keys()) {
        val item = files.optJSONObject(path) ?: continue
        out[path] = Entry(item.optString("hash"), item.optString("etag"), item.optLong("size", -1), item.optLong("ctime"))
    }
    return out to root.optString("pair")
}

private fun saveState(file: File, identity: String, state: Map<String, Entry>) {
    val files = JSONObject()
    for ((path, entry) in state) {
        files.put(path, JSONObject().put("hash", entry.hash).put("etag", entry.etag)
            .put("size", entry.size).put("ctime", entry.ctime))
    }
    writeFile(file, JSONObject().put("version", 1).put("pair", identity).put("files", files).toString().toByteArray())
}

private enum class Step { None, Upload, Download, DeleteHere, DeleteThere, Both, Forget }

/** One sync run. [stateDir] holds hashes, ETags and the last synced copy of text files. */
fun run(vault: File, stateDir: File, remote: Remote, options: Options): Report {
    val report = Report()
    fun tell(progress: Progress) = options.progress?.invoke(progress)
    try {
        tell(Progress())
        val stateFile = File(stateDir, "state.json")
        val baseDir = File(stateDir, "base")
        val (state, savedFor) = loadState(stateFile)
        val identity = options.identity.ifEmpty { savedFor }
        if (savedFor.isNotEmpty() && savedFor != identity && state.isNotEmpty()) {
            // The pair now points at another folder or server: what was synced with the old one
            // says nothing about this one, and would make its files look deleted.
            state.clear()
            if (!options.dryRun) baseDir.deleteRecursively()
            report.notices += "The pair's folder or server changed, so this sync starts over: files on both " +
                "sides are compared, and nothing is deleted."
        }

        // This side: every syncable file and its hash. The folder must be there and readable:
        // a missing folder (an unmounted card) would otherwise look like every file deleted.
        if (!vault.isDirectory) throw IOException("The local folder ${vault.path} is missing.")
        val local = sortedMapOf<String, String>() // path -> hash
        val scanned = mutableMapOf<String, Pair<Long, Long>>() // path -> size, change time
        // Folders (ending in '/') and files that could not be read: left alone on both sides, as
        // their files would otherwise look deleted.
        val unreadable = mutableListOf<String>()
        // Symbolic links are never followed or synced, like the Nextcloud client: what they point
        // to could be outside the folder. Left alone on both sides, so nothing is written through
        // them or deleted because of them.
        val links = report.links
        fun skipped(path: String) = unreadable.any { path == it || (it.endsWith('/') && path.startsWith(it)) } ||
            links.any { path == it || path.startsWith("$it/") }
        fun unreadableHere(path: String, why: String) {
            unreadable += path
            report.events += Event(Event.Kind.Error, path, "could not be read here, so it was left alone: $why")
            if (report.error.isEmpty()) report.error = "“$path” could not be read here, so it was left alone."
        }
        fun walk(folder: File, prefix: String) {
            val children = folder.listFiles()
            if (children == null) {
                if (prefix.isEmpty()) throw IOException("Could not read the local folder ${vault.path}.")
                unreadableHere(prefix, "the folder cannot be listed")
                return
            }
            for (child in children.sortedBy { it.name }) {
                val relative = prefix + child.name
                val attributes = try {
                    Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    continue // gone meanwhile: really not here
                } catch (failure: IOException) {
                    // Listed but not looked at: never "deleted".
                    if (options.include(relative) || options.include("$relative/")) unreadableHere(relative, failure.toString())
                    continue
                }
                when {
                    attributes.isSymbolicLink -> if (options.include(relative) || options.include("$relative/")) links += relative
                    attributes.isDirectory -> if (options.include("$relative/")) walk(child, "$relative/")
                    attributes.isRegularFile && options.include(relative) -> {
                        // Same size and change time as when last hashed: the hash still holds. The
                        // stamp is taken before reading, so an edit made while hashing is seen next time.
                        val stamped = stamp(child)
                        val known = state[relative]
                        local[relative] = if (known != null && known.size == stamped.first && known.ctime == stamped.second &&
                            known.hash.isNotEmpty()) known.hash else try {
                            sha256File(child).also {
                                if (known != null && known.hash == it) state[relative] = entry(stamped, it, known.etag) // touched, not changed
                            }
                        } catch (failure: IOException) {
                            if (child.exists()) unreadableHere(relative, failure.message ?: failure.toString())
                            continue
                        }
                        scanned[relative] = stamped
                    }
                }
            }
        }
        walk(vault, "")
        links.sort()
        val there = sortedMapOf<String, RemoteFile>()
        for (file in remote.list()) {
            if (!safePath(file.path)) {
                report.events += Event(Event.Kind.Error, file.path, "the server listed a name that leads outside the folder; left alone")
                continue
            }
            if (options.include(file.path)) there[file.path] = file // the rules decide here too, whatever the server lists
        }

        val paths = sortedSetOf<String>().apply { addAll(local.keys); addAll(there.keys); addAll(state.keys) }
        val plan = mutableListOf<Pair<String, Step>>()
        var deletions = 0
        for (path in paths) {
            if (skipped(path)) continue
            val l = local[path]
            val r = there[path]
            val s = state[path]
            val step = if (s == null) {
                when {
                    l != null && r != null -> Step.Both
                    l != null -> Step.Upload
                    r != null -> Step.Download
                    else -> Step.None
                }
            } else {
                val changedL = l == null || l != s.hash
                val changedR = r == null || r.etag != s.etag
                when {
                    l == null && r == null -> Step.Forget
                    l == null -> if (changedR) Step.Download else Step.DeleteThere // deleted here
                    r == null -> if (changedL) Step.Upload else Step.DeleteHere // deleted on the server
                    changedL && changedR -> Step.Both
                    changedL -> Step.Upload
                    changedR -> Step.Download
                    else -> Step.None
                }
            }
            if (step == Step.DeleteHere || step == Step.DeleteThere) deletions++
            if (step != Step.None) plan += path to step
        }
        // Something wiping most files (a broken mount, an emptied folder) should not spread. A side
        // that is empty while the last sync saw files is that case however few files there were:
        // nothing at all syncs then. Otherwise only the deletions wait, and everything else goes on,
        // so a big clean-up never keeps an edit from the other devices.
        val total = maxOf(local.size, there.size)
        val emptied = state.size >= 2 && (local.isEmpty() || there.isEmpty()) && unreadable.isEmpty()
        if (!options.allowMassDelete && deletions > 0 && emptied) {
            val why = if (local.isEmpty()) " on the server, as the local folder is empty" else " here, as the server's folder is empty"
            report.error = "Sync stopped: $deletions ${if (deletions == 1) "file" else "files"} would be deleted$why. " +
                "Check both sides, then force the sync."
            report.massDelete = true
            return report
        }
        // Deletions that wait keep waiting, also when new files make them a smaller share.
        val heldMark = File(stateDir, "held")
        val hold = !options.allowMassDelete && deletions > 5 && (deletions * 4 > total || heldMark.exists())
        if (hold) {
            plan.removeAll { it.second == Step.DeleteHere || it.second == Step.DeleteThere }
            report.massDelete = true
        }
        if (!options.dryRun) if (hold) writeFile(heldMark, ByteArray(0)) else heldMark.delete()
        val heldMessage = "$deletions files would be deleted, so they wait; everything else syncs. " +
            "Check both sides, then force the sync."

        // A folder deleted here goes on the server too, after its files: only a folder whose files
        // were synced before ([deleted] holds those just deleted there), that is really missing here
        // (not unreadable, not a link, not left out by the rules), and that holds nothing else
        // there. The server checks the last part itself (Remote.removeFolder). Deepest first.
        fun goneFolders(deleted: Set<String>): List<String> {
            val folders = sortedSetOf<String>()
            for (path in deleted) {
                var slash = path.lastIndexOf('/')
                while (slash > 0) {
                    folders += path.substring(0, slash)
                    slash = path.lastIndexOf('/', slash - 1)
                }
            }
            return folders.filter { folder ->
                val prefix = "$folder/"
                !skipped(prefix) && !skipped(folder) && options.include(prefix) &&
                    Files.notExists(File(vault, folder).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    there.subMap(prefix, "${folder}0").keys.all { it in deleted } // '0' sorts right after '/'
            }.sortedByDescending { folder -> folder.count { it == '/' } }
        }

        if (options.dryRun) {
            for ((path, step) in plan) {
                when (step) {
                    Step.Upload -> { report.events += Event(Event.Kind.Upload, path, "would upload", path !in there); report.uploaded++ }
                    Step.Download -> { report.events += Event(Event.Kind.Download, path, "would download", path !in local); report.downloaded++ }
                    Step.DeleteHere -> { report.events += Event(Event.Kind.DeletedHere, path, "would delete here"); report.deletedHere++ }
                    Step.DeleteThere -> { report.events += Event(Event.Kind.DeletedThere, path, "would delete on the server"); report.deletedThere++ }
                    Step.Both -> report.events += Event(Event.Kind.Merged, path,
                        if (path in state) "changed on both sides: would merge or keep both"
                        else "on both sides: would compare, keep both if different")
                    else -> {}
                }
            }
            for (folder in goneFolders(plan.filter { it.second == Step.DeleteThere }.map { it.first }.toSet())) {
                report.events += Event(Event.Kind.DeletedThere, "$folder/", "would delete the folder on the server")
            }
            if (hold) report.error = heldMessage
            tell(Progress(Progress.Phase.Done, plan.size, plan.size))
            return report
        }

        fun saveBase(path: String, text: ByteArray) {
            val base = File(baseDir, path)
            if (mergeable(text)) writeFile(base, text) else base.delete()
        }
        fun saveBaseFile(path: String, file: File) {
            if (file.length() <= TEXT_LIMIT) saveBase(path, file.readBytes()) else File(baseDir, path).delete()
        }
        fun partFor(file: File) = File(file.parentFile, file.name + ".navette.part")
        // A file about to be replaced or trashed here must be as the scan found it: an edit made
        // while the run went on wins, and the file syncs again next time. [part] goes if not.
        fun unchangedSinceScan(path: String, part: File?) {
            val found = scanned[path]
            val now = File(vault, path)
            val same = if (found == null) !now.exists() else now.exists() && stamp(now) == found
            if (!same) {
                part?.delete()
                throw IOException("changed here during the sync; it syncs next time")
            }
        }
        // A conflict copy's name that no file here or on the server has yet.
        fun freeConflictName(path: String): String {
            var copy = 1
            while (true) {
                val name = conflictName(path, copy++)
                if (!File(vault, name).exists() && name !in there) return name
            }
        }

        val deletedThere = mutableSetOf<String>()
        // Saved along the way too, so a run cut short (an update, a reboot) resumes where it was.
        var saved = System.currentTimeMillis()
        plan.forEachIndexed { done, (path, step) ->
            val action = when (step) {
                Step.Upload -> Progress.Action.Uploading
                Step.Download -> Progress.Action.Downloading
                Step.Both -> if (path in state) Progress.Action.Merging else Progress.Action.Comparing
                Step.DeleteHere, Step.DeleteThere -> Progress.Action.Deleting
                else -> Progress.Action.None
            }
            tell(Progress(Progress.Phase.Working, done, plan.size, path, action = action))
            // How far a transfer is, at most every half megabyte.
            val size = maxOf(there[path]?.size ?: 0, File(vault, path).length())
            var reported = 0L
            val meter: (Long) -> Unit = { bytes ->
                if (bytes - reported >= 512 * 1024 || bytes >= size) {
                    reported = bytes
                    tell(Progress(Progress.Phase.Working, done, plan.size, path, bytes = bytes, size = size, action = action))
                }
            }
            val eventsBefore = report.events.size
            try {
                val file = File(vault, path)
                when (step) {
                    Step.Upload -> {
                        val r = there[path]
                        val stamped = stamp(file) // before reading: an edit during the upload is seen next time
                        val hash = sha256File(file)
                        val etag = remote.putFile(path, file, r?.etag ?: "", meter)
                        state[path] = entry(stamped, hash, etag)
                        saveBaseFile(path, file)
                        report.uploaded++
                        report.events += Event(Event.Kind.Upload, path, created = r == null)
                    }
                    Step.Download -> {
                        val created = !file.exists()
                        // Into a part file first: a cut connection never leaves half a file in place.
                        val part = partFor(file)
                        val etag = remote.getFile(path, part, meter).ifEmpty { there.getValue(path).etag }
                        val hash = sha256File(part)
                        unchangedSinceScan(path, part)
                        val stamped = stamp(part) // the rename changes the time, so the next scan hashes it once more
                        if (!part.renameTo(file)) throw IOException("could not write ${file.path}")
                        state[path] = entry(stamped, hash, etag)
                        saveBaseFile(path, file)
                        report.downloaded++
                        report.events += Event(Event.Kind.Download, path, created = created)
                    }
                    Step.DeleteHere -> {
                        unchangedSinceScan(path, null)
                        // Into Navette's trash, so it can be brought back.
                        val trashed = discard(file, path, options.trash)
                        state.remove(path)
                        File(baseDir, path).delete()
                        // A folder emptied by deletions from the server goes too, as it did there.
                        var folder = file.parentFile
                        while (folder != null && folder != vault && folder.list()?.isEmpty() == true && folder.delete()) {
                            folder = folder.parentFile
                        }
                        report.deletedHere++
                        report.events += Event(Event.Kind.DeletedHere, path, if (trashed) "moved to Trash" else "deleted")
                    }
                    Step.DeleteThere -> {
                        remote.remove(path, there.getValue(path).etag)
                        deletedThere += path
                        state.remove(path)
                        File(baseDir, path).delete()
                        report.deletedThere++
                        report.events += Event(Event.Kind.DeletedThere, path)
                    }
                    Step.Forget -> {
                        state.remove(path)
                        File(baseDir, path).delete()
                    }
                    Step.Both -> {
                        val names = Names(::freeConflictName, ::unchangedSinceScan)
                        both(vault, baseDir, path, file, there.getValue(path), state, report, remote, ::saveBase, ::partFor, names, meter)
                    }
                    Step.None -> {}
                }
            } catch (failure: Exception) {
                val message = failure.message ?: failure.toString()
                report.events += Event(Event.Kind.Error, path, message)
                if (report.error.isEmpty()) report.error = message // keep going; the rest may still sync
            }
            tell(Progress(Progress.Phase.Working, done + 1, plan.size, path,
                if (report.events.size > eventsBefore) report.events.last() else null))
            if (System.currentTimeMillis() - saved > 10_000) {
                saveState(stateFile, identity, state)
                saved = System.currentTimeMillis()
            }
        }
        saveState(stateFile, identity, state)
        for (folder in goneFolders(deletedThere)) {
            val event = try {
                if (remote.removeFolder(folder)) Event(Event.Kind.DeletedThere, "$folder/", "folder") else null
            } catch (failure: Exception) {
                val message = failure.message ?: failure.toString()
                if (report.error.isEmpty()) report.error = message
                Event(Event.Kind.Error, "$folder/", message)
            }
            if (event != null) {
                report.events += event
                tell(Progress(Progress.Phase.Working, plan.size, plan.size, "$folder/", event))
            }
        }
        if (hold && report.error.isEmpty()) report.error = heldMessage
        tell(Progress(Progress.Phase.Done, plan.size, plan.size))
    } catch (failure: Exception) {
        report.error = failure.message ?: failure.toString()
    }
    return report
}

/** How a run names conflict copies, and its check that a file is still as the scan found it. */
private class Names(val free: (String) -> String, val unchanged: (String, File?) -> Unit)

/** A file present on both sides with changes on both (or no history): merge, or keep both. */
private fun both(
    vault: File, baseDir: File, path: String, file: File, r: RemoteFile, state: MutableMap<String, Entry>, report: Report,
    remote: Remote, saveBase: (String, ByteArray) -> Unit, partFor: (File) -> File, names: Names, meter: (Long) -> Unit,
) {
    // Never synced before (a new device or pair): this side's copy may be stale, as Round Sync's
    // were, so the server's version stays the file and this one is kept beside it. With a
    // history, both sides really edited it: this side's version goes up, the server's beside it.
    val known = path in state
    val keptHere = "this device's version kept as "
    if (file.length() > TEXT_LIMIT || r.size > TEXT_LIMIT) {
        // Too big to merge: compare, and keep both when they differ.
        val part = partFor(file)
        val etag = remote.getFile(path, part, meter).ifEmpty { r.etag }
        val stamped = stamp(file)
        val mine = sha256File(file)
        val theirs = sha256File(part)
        if (theirs == mine) {
            part.delete()
            state[path] = entry(stamped, mine, etag)
            return
        }
        names.unchanged(path, part)
        val copy = names.free(path)
        if (!known) {
            val placed = stamp(part)
            if (!file.renameTo(File(vault, copy)) || !part.renameTo(file)) throw IOException("could not write $copy")
            report.events += Event(Event.Kind.Conflict, path, keptHere + copy)
            state[path] = entry(placed, theirs, etag)
            report.conflicts++
            return
        }
        if (!part.renameTo(File(vault, copy))) throw IOException("could not write $copy")
        report.events += Event(Event.Kind.Conflict, path, "server version kept as $copy")
        val newEtag = remote.putFile(path, file, etag, meter)
        state[path] = entry(stamped, mine, newEtag)
        report.conflicts++
        return
    }
    val stamped = stamp(file)
    val mine = file.readBytes()
    val (theirs, gotEtag) = remote.get(path)
    val etag = gotEtag.ifEmpty { r.etag }
    if (mine.contentEquals(theirs)) {
        state[path] = entry(stamped, sha256(mine), etag)
        saveBase(path, mine)
        return
    }
    // What was read must still be the file before it is replaced.
    fun replace(data: ByteArray): Pair<Long, Long> {
        if (stamp(file) != stamped) throw IOException("changed here during the sync; it syncs next time")
        writeFile(file, data)
        return stamp(file)
    }
    val baseFile = File(baseDir, path)
    var merged: String? = null
    if (mergeable(mine) && mergeable(theirs) && baseFile.exists()) {
        merged = merge3(baseFile.readText(), mine.toString(Charsets.UTF_8), theirs.toString(Charsets.UTF_8))
    }
    if (merged != null) {
        val data = merged.toByteArray()
        val placed = replace(data)
        val newEtag = remote.put(path, data, etag)
        state[path] = entry(placed, sha256(data), newEtag)
        saveBase(path, data)
        report.merged++
        report.events += Event(Event.Kind.Merged, path, "changed on both sides, merged")
    } else if (!known) {
        val copy = names.free(path)
        writeFile(File(vault, copy), mine)
        val placed = replace(theirs)
        report.events += Event(Event.Kind.Conflict, path, keptHere + copy)
        state[path] = entry(placed, sha256(theirs), etag)
        saveBase(path, theirs)
        report.conflicts++
    } else {
        // Keep both: the server's version beside this one, which goes up as the file.
        val copy = names.free(path)
        writeFile(File(vault, copy), theirs)
        report.events += Event(Event.Kind.Conflict, path, "server version kept as $copy")
        val newEtag = remote.put(path, mine, etag)
        state[path] = entry(stamped, sha256(mine), newEtag)
        saveBase(path, mine)
        report.conflicts++
    }
}
