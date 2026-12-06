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
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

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
        Merged("merged"), Conflict("conflict"), Error("error");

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
    var error = "" // empty on success
    var massDelete = false // stopped by the mass-delete guard
}

class Options(
    val include: Filter,
    val allowMassDelete: Boolean = false, // otherwise more than a quarter of the files (and over 5) stops the run
    val trash: ((File, String) -> Boolean)? = null, // moves a file deleted on the server somewhere safe
    val dryRun: Boolean = false,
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

/** For each base line, the index of the line it matches in [other] (longest common subsequence), or -1. */
private fun matchLines(base: List<String>, other: List<String>): IntArray {
    val n = base.size
    val m = other.size
    val table = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            table[i][j] = if (base[i] == other[j]) table[i + 1][j + 1] + 1 else maxOf(table[i + 1][j], table[i][j + 1])
        }
    }
    val match = IntArray(n) { -1 }
    var i = 0
    var j = 0
    while (i < n && j < m) {
        if (base[i] == other[j]) {
            match[i] = j
            i++
            j++
        } else if (table[i + 1][j] >= table[i][j + 1]) {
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
    val ml = matchLines(b, l)
    val mr = matchLines(b, r)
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

fun conflictName(path: String, now: LocalDateTime = LocalDateTime.now()): String {
    val stamp = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm"))
    val slash = path.lastIndexOf('/')
    val dot = path.lastIndexOf('.')
    if (dot < 0 || dot < slash || dot == slash + 1) return "$path (conflict $stamp)"
    return "${path.substring(0, dot)} (conflict $stamp)${path.substring(dot)}"
}

/** The sync state: per file, the hash and ETag both sides had after the last sync. */
private data class Entry(val hash: String, val etag: String, val size: Long = -1, val mtime: Long = 0)

private fun withStamp(file: File, hash: String, etag: String) = Entry(hash, etag, file.length(), file.lastModified())

private fun loadState(file: File): MutableMap<String, Entry> {
    val out = sortedMapOf<String, Entry>()
    if (!file.exists()) return out
    val files = JSONObject(file.readText()).optJSONObject("files") ?: return out
    for (path in files.keys()) {
        val item = files.getJSONObject(path)
        out[path] = Entry(item.optString("hash"), item.optString("etag"), item.optLong("size", -1), item.optLong("mtime"))
    }
    return out
}

private fun saveState(file: File, state: Map<String, Entry>) {
    val files = JSONObject()
    for ((path, entry) in state) {
        files.put(path, JSONObject().put("hash", entry.hash).put("etag", entry.etag)
            .put("size", entry.size).put("mtime", entry.mtime))
    }
    writeFile(file, JSONObject().put("version", 1).put("files", files).toString().toByteArray())
}

private enum class Step { None, Upload, Download, DeleteHere, DeleteThere, Both, Forget }

/** Every syncable file under [root] and its relative path, skipping excluded folders whole. */
private fun walk(root: File, include: Filter, visit: (String, File) -> Unit) {
    fun go(folder: File, prefix: String) {
        val children = folder.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            val relative = prefix + child.name
            if (child.isDirectory) {
                if (include("$relative/")) go(child, "$relative/")
            } else if (child.isFile && include(relative)) {
                visit(relative, child)
            }
        }
    }
    go(root, "")
}

/** One sync run. [stateDir] holds hashes, ETags and the last synced copy of text files. */
fun run(vault: File, stateDir: File, remote: Remote, options: Options): Report {
    val report = Report()
    fun tell(progress: Progress) = options.progress?.invoke(progress)
    try {
        tell(Progress())
        if (!vault.isDirectory) throw IOException("The local folder ${vault.path} is missing.")
        val stateFile = File(stateDir, "state.json")
        val baseDir = File(stateDir, "base")
        val state = loadState(stateFile)

        // This side: every syncable file and its hash.
        val local = sortedMapOf<String, String>()
        walk(vault, options.include) { relative, file ->
            // Same size and change time as when last hashed: the hash still holds.
            val known = state[relative]
            local[relative] = if (known != null && known.size == file.length() && known.mtime == file.lastModified() &&
                known.hash.isNotEmpty()) known.hash else sha256File(file)
        }
        val there = remote.list().associateBy { it.path }

        val paths = sortedSetOf<String>().apply { addAll(local.keys); addAll(there.keys); addAll(state.keys) }
        val plan = mutableListOf<Pair<String, Step>>()
        var deletions = 0
        for (path in paths) {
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
        // Something wiping most files (a broken mount, an emptied folder) should not spread.
        val total = maxOf(local.size, there.size)
        if (!options.allowMassDelete && deletions > 5 && deletions * 4 > total) {
            report.error = "Sync stopped: $deletions files would be deleted. Check both sides, then force the sync."
            report.massDelete = true
            return report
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
                        val hash = sha256File(file)
                        val etag = remote.putFile(path, file, r?.etag ?: "", meter)
                        state[path] = withStamp(file, hash, etag)
                        saveBaseFile(path, file)
                        report.uploaded++
                        report.events += Event(Event.Kind.Upload, path, created = r == null)
                    }
                    Step.Download -> {
                        val created = !file.exists()
                        // Into a part file first: a cut connection never leaves half a file in place.
                        val part = partFor(file)
                        val etag = remote.getFile(path, part, meter)
                        if (!part.renameTo(file)) throw IOException("could not write ${file.path}")
                        state[path] = withStamp(file, sha256File(file), etag.ifEmpty { there.getValue(path).etag })
                        saveBaseFile(path, file)
                        report.downloaded++
                        report.events += Event(Event.Kind.Download, path, created = created)
                    }
                    Step.DeleteHere -> {
                        // Into Navette's trash, so it can be brought back.
                        val trashed = options.trash?.invoke(file, path) == true
                        if (!trashed && file.exists() && !file.delete()) throw IOException("could not delete ${file.path}")
                        state.remove(path)
                        File(baseDir, path).delete()
                        report.deletedHere++
                        report.events += Event(Event.Kind.DeletedHere, path, if (trashed) "moved to Trash" else "deleted")
                    }
                    Step.DeleteThere -> {
                        remote.remove(path, there.getValue(path).etag)
                        state.remove(path)
                        File(baseDir, path).delete()
                        report.deletedThere++
                        report.events += Event(Event.Kind.DeletedThere, path)
                    }
                    Step.Forget -> {
                        state.remove(path)
                        File(baseDir, path).delete()
                    }
                    Step.Both -> both(vault, baseDir, path, file, there.getValue(path), state, report, remote, ::saveBase, ::partFor, meter)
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
                saveState(stateFile, state)
                saved = System.currentTimeMillis()
            }
        }
        saveState(stateFile, state)
        tell(Progress(Progress.Phase.Done, plan.size, plan.size))
    } catch (failure: Exception) {
        report.error = failure.message ?: failure.toString()
    }
    return report
}

/** A file present on both sides with changes on both (or no history): merge, or keep both. */
private fun both(
    vault: File, baseDir: File, path: String, file: File, r: RemoteFile, state: MutableMap<String, Entry>, report: Report,
    remote: Remote, saveBase: (String, ByteArray) -> Unit, partFor: (File) -> File, meter: (Long) -> Unit,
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
        if (sha256File(part) == sha256File(file)) {
            part.delete()
            state[path] = withStamp(file, sha256File(file), etag)
            return
        }
        val copy = conflictName(path)
        if (!known) {
            if (!file.renameTo(File(vault, copy)) || !part.renameTo(file)) throw IOException("could not write $copy")
            report.events += Event(Event.Kind.Conflict, path, keptHere + copy)
            state[path] = withStamp(file, sha256File(file), etag)
            report.conflicts++
            return
        }
        if (!part.renameTo(File(vault, copy))) throw IOException("could not write $copy")
        report.events += Event(Event.Kind.Conflict, path, "server version kept as $copy")
        val newEtag = remote.putFile(path, file, etag, meter)
        state[path] = withStamp(file, sha256File(file), newEtag)
        report.conflicts++
        return
    }
    val mine = file.readBytes()
    val (theirs, gotEtag) = remote.get(path)
    val etag = gotEtag.ifEmpty { r.etag }
    if (mine.contentEquals(theirs)) {
        state[path] = withStamp(file, sha256(mine), etag)
        saveBase(path, mine)
        return
    }
    val baseFile = File(baseDir, path)
    var merged: String? = null
    if (mergeable(mine) && mergeable(theirs) && baseFile.exists()) {
        merged = merge3(baseFile.readText(), mine.toString(Charsets.UTF_8), theirs.toString(Charsets.UTF_8))
    }
    if (merged != null) {
        val data = merged.toByteArray()
        writeFile(file, data)
        val newEtag = remote.put(path, data, etag)
        state[path] = withStamp(file, sha256(data), newEtag)
        saveBase(path, data)
        report.merged++
        report.events += Event(Event.Kind.Merged, path, "changed on both sides, merged")
    } else if (!known) {
        val copy = conflictName(path)
        writeFile(File(vault, copy), mine)
        writeFile(file, theirs)
        report.events += Event(Event.Kind.Conflict, path, keptHere + copy)
        state[path] = withStamp(file, sha256(theirs), etag)
        saveBase(path, theirs)
        report.conflicts++
    } else {
        // Keep both: the server's version beside this one, which goes up as the file.
        val copy = conflictName(path)
        writeFile(File(vault, copy), theirs)
        report.events += Event(Event.Kind.Conflict, path, "server version kept as $copy")
        val newEtag = remote.put(path, mine, etag)
        state[path] = withStamp(file, sha256(mine), newEtag)
        saveBase(path, mine)
        report.conflicts++
    }
}
