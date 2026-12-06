package local.navette.android

import android.os.FileObserver
import java.io.File

/**
 * Watches a folder and every folder below it (FileObserver watches one folder only), calling
 * [changed] with the relative path of anything created, written, moved or deleted. New
 * subfolders are watched as they appear.
 */
class Watcher(private val root: File, private val include: (String) -> Boolean, private val changed: () -> Unit) {
    private val observers = mutableMapOf<String, FileObserver>()

    private val mask = FileObserver.CLOSE_WRITE or FileObserver.CREATE or FileObserver.DELETE or
        FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF

    @Synchronized
    fun start() {
        watch(root, "")
    }

    @Synchronized
    fun stop() {
        observers.values.forEach { it.stopWatching() }
        observers.clear()
    }

    private fun watch(folder: File, prefix: String) {
        if (prefix in observers) return
        val observer = object : FileObserver(folder, mask) {
            override fun onEvent(event: Int, path: String?) = handle(folder, prefix, event, path)
        }
        observers[prefix] = observer
        observer.startWatching()
        folder.listFiles()?.filter { it.isDirectory }?.forEach { child ->
            val relative = prefix + child.name + "/"
            if (include(relative)) watch(child, relative)
        }
    }

    @Synchronized
    private fun handle(folder: File, prefix: String, event: Int, name: String?) {
        val kind = event and FileObserver.ALL_EVENTS
        if (kind == FileObserver.DELETE_SELF || kind == FileObserver.MOVE_SELF) {
            observers.remove(prefix)?.stopWatching()
            if (prefix.isNotEmpty()) changed()
            return
        }
        if (name == null) return
        val child = File(folder, name)
        val isFolder = child.isDirectory
        val relative = prefix + name + if (isFolder) "/" else ""
        if (!include(relative)) return
        if (isFolder && (kind == FileObserver.CREATE || kind == FileObserver.MOVED_TO)) watch(child, relative)
        if (isFolder && kind == FileObserver.CREATE) return // empty until files arrive in it
        changed()
    }
}
