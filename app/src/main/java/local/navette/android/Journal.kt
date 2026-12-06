package local.navette.android

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import local.navette.sync.Event
import org.json.JSONObject
import java.io.File

/** One line of the activity log. */
data class LogEntry(val id: Long, val time: Long, val pair: String, val kind: Event.Kind, val path: String, val detail: String, val created: Boolean)

/** The activity log: log.jsonl in the app's files, the newest entries also in memory. */
object Journal {
    private const val KEEP = 2000
    private lateinit var file: File
    private var next = 0L // a unique id per entry, for the lists
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries

    fun init(context: Context) {
        if (::file.isInitialized) return
        file = File(context.filesDir, "log.jsonl")
        if (!file.exists()) return
        _entries.value = file.readLines().takeLast(KEEP).mapNotNull { line ->
            runCatching {
                val o = JSONObject(line)
                LogEntry(next++, o.getLong("time"), o.getString("pair"), Event.Kind.of(o.getString("kind")), o.optString("path"),
                    o.optString("detail"), o.optBoolean("created"))
            }.getOrNull()
        }
    }

    @Synchronized
    fun add(pair: String, events: List<Event>) {
        if (events.isEmpty()) return
        val now = System.currentTimeMillis()
        val added = events.map { LogEntry(next++, now, pair, it.kind, it.path, it.detail, it.created) }
        file.appendText(added.joinToString("") {
            JSONObject().put("time", it.time).put("pair", it.pair).put("kind", it.kind.label).put("path", it.path)
                .put("detail", it.detail).put("created", it.created).toString() + "\n"
        })
        _entries.update { (it + added).takeLast(KEEP) }
        // Keep the file from growing without end: trim it back when it doubles.
        if (file.length() > 2_000_000) {
            file.writeText(file.readLines().takeLast(KEEP).joinToString("\n", postfix = "\n"))
        }
    }

    @Synchronized
    fun forget(pair: String) {
        _entries.update { list -> list.filter { it.pair != pair } }
    }
}
