package local.navette.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.Os
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import local.escale.integration.EscaleProvider
import local.navette.sync.Conflict
import local.navette.sync.changeTime
import local.navette.sync.Event
import local.navette.sync.Options
import local.navette.sync.Progress
import local.navette.sync.WebDav
import local.navette.sync.conflicts
import local.navette.sync.included
import local.navette.sync.resolveConflict
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/** What a pair is doing, for the screens and the notification. */
data class PairStatus(
    val state: State = State.Idle,
    val lastSync: Long = 0,
    val error: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val path: String = "",
    val bytes: Long = 0, // of the file being moved now
    val size: Long = 0,
    val action: Progress.Action = Progress.Action.None,
) {
    /** The run's progress, counting the part of the current file already moved. */
    val fraction: Float?
        get() = if (total == 0) null else ((done + if (size > 0) bytes.toFloat() / size else 0f) / total).coerceIn(0f, 1f)

    enum class State { Idle, Listing, Syncing, Error, Stopped, Paused, Offline }
}

/**
 * Runs every pair like the desktop daemon: syncs a few seconds after local changes settle,
 * checks the server on the pair's interval, and once more when the network comes back.
 */
object Hub {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> = _config
    private val _status = MutableStateFlow<Map<String, PairStatus>>(emptyMap())
    val status: StateFlow<Map<String, PairStatus>> = _status
    private val _online = MutableStateFlow(true)
    val online: StateFlow<Boolean> = _online
    // Each pair's conflict copies waiting to be settled, found again after each of its runs.
    private val _conflicts = MutableStateFlow<Map<String, List<Conflict>>>(emptyMap())
    val conflicts: StateFlow<Map<String, List<Conflict>>> = _conflicts
    private val loggedLinks = mutableMapOf<String, List<String>>() // per pair: links already in the log
    private val workers = mutableMapOf<String, Worker>()
    /** Whether the service is running and has the pairs watched. */
    @Volatile var watching = false
        private set
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun appContext(): Context = app

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        changeTime = { file ->
            val found = try {
                Os.stat(file.path)
            } catch (failure: ErrnoException) {
                throw IOException(failure)
            }
            found.st_size to found.st_ctim.tv_sec * 1_000_000_000 + found.st_ctim.tv_nsec
        }
        Journal.init(app)
        _config.value = Store.load(app)
        _status.value = _config.value.pairs.associate { it.name to PairStatus(if (it.paused) PairStatus.State.Paused else PairStatus.State.Idle) }
        scope.launch { _config.value.pairs.forEach(::findConflicts) }
        scope.launch { tellEscale() }
    }

    /** Keeps Escale's widget current, at most twice a second during a run. */
    @OptIn(FlowPreview::class)
    private suspend fun tellEscale() =
        combine(_config, _status, _online, _conflicts) { config, status, online, conflicts ->
            // Not the bytes and path of the file being moved: the widget does not show them.
            listOf(config, status.mapValues { (_, s) -> listOf(s.state, s.lastSync, s.error, s.done, s.total) }, online, conflicts)
        }.distinctUntilChanged().sample(500).collect { EscaleProvider.changed(app) }

    private fun findConflicts(pair: SyncPair) {
        val found = runCatching { conflicts(File(pair.local), include(pair)) }.getOrDefault(emptyList())
        _conflicts.update { it + (pair.name to found) }
    }

    /**
     * Settles a conflict here: keeps the file (the copy goes) or puts the copy in its place.
     * What goes is moved to Navette's trash; the sync that follows carries it to the server.
     */
    fun resolve(name: String, conflict: Conflict, useCopy: Boolean) {
        val pair = _config.value.pairs.firstOrNull { it.name == name } ?: return
        scope.launch {
            try {
                resolveConflict(File(pair.local), conflict, useCopy) { file, path -> Trash.move(app, name, file, path) }
            } catch (failure: Exception) {
                Journal.add(name, listOf(Event(Event.Kind.Error, conflict.copy, failure.message ?: failure.toString())))
            }
            findConflicts(pair)
            if (!pair.paused) syncNow(name)
        }
    }

    /** Called by the service: watch every pair and the network. */
    @Synchronized
    fun startWatching() {
        if (watching) return
        watching = true
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var validated = true

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                // Android's own check of the connection only says when to try again: a VPN or a
                // filtering DNS can make it fail for good while the server is within reach.
                val now = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val checked = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val back = (now && !_online.value) || (checked && !validated)
                _online.value = now
                validated = checked
                if (back) syncAll()
            }

            override fun onLost(network: Network) {
                _online.value = false
            }
        }
        _online.value = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        connectivity.registerDefaultNetworkCallback(callback)
        networkCallback = callback
        Trash.purge(app)
        rebuild()
    }

    @Synchronized
    fun stopWatching() {
        watching = false
        networkCallback?.let { app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        networkCallback = null
        workers.values.forEach { it.stop() }
        workers.clear()
    }

    /** Workers for the current pairs: new ones start, removed or changed ones stop. */
    @Synchronized
    private fun rebuild() {
        val pairs = _config.value.pairs.associateBy { it.name }
        for ((name, worker) in workers.toMap()) {
            if (pairs[name] != worker.pair) {
                worker.stop()
                workers.remove(name)
            }
        }
        if (!watching) return
        for (pair in pairs.values) {
            if (pair.paused || pair.name in workers) continue
            workers[pair.name] = Worker(pair).also { it.start() }
        }
    }

    private fun setStatus(name: String, change: (PairStatus) -> PairStatus) =
        _status.update { it + (name to change(it[name] ?: PairStatus())) }

    fun syncNow(name: String, force: Boolean = false) {
        val pair = _config.value.pairs.firstOrNull { it.name == name } ?: return
        (synchronized(this) { workers[name] } ?: Worker(pair)).request(0, force)
    }

    fun syncAll() = _config.value.pairs.filter { !it.paused }.forEach { syncNow(it.name) }

    @Synchronized
    fun saveConfig(change: (Config) -> Config) {
        val config = change(_config.value)
        Store.save(app, config)
        _config.value = config
        _status.update { status ->
            config.pairs.associate { pair ->
                val old = status[pair.name] ?: PairStatus()
                pair.name to when {
                    pair.paused -> old.copy(state = PairStatus.State.Paused)
                    old.state == PairStatus.State.Paused -> old.copy(state = PairStatus.State.Idle)
                    else -> old
                }
            }
        }
        rebuild()
    }

    fun setPaused(name: String, paused: Boolean) =
        saveConfig { c -> c.copy(pairs = c.pairs.map { if (it.name == name) it.copy(paused = paused) else it }) }

    fun savePair(previousName: String?, pair: SyncPair) {
        saveConfig { c ->
            val others = c.pairs.filter { it.name != previousName && it.name != pair.name }
            c.copy(pairs = (others + pair).sortedBy { it.name.lowercase() })
        }
        if (previousName != null && previousName != pair.name) {
            Store.stateDir(app, previousName).renameTo(Store.stateDir(app, pair.name))
            _conflicts.update { it - previousName }
        }
        scope.launch { findConflicts(pair) }
        syncNow(pair.name)
    }

    /** Forgets a pair; its files stay on both sides. */
    fun removePair(name: String) {
        saveConfig { c -> c.copy(pairs = c.pairs.filter { it.name != name }) }
        Store.stateDir(app, name).deleteRecursively()
        Journal.forget(name)
        _conflicts.update { it - name }
    }

    fun saveAccount(account: Account, password: String) {
        Secrets.store(app, password)
        saveConfig { it.copy(account = account) }
        syncAll()
    }

    fun include(pair: SyncPair): (String) -> Boolean = { included(it, pair.hidden, pair.ignore) }

    /** The rules [include] follows for a pair, as text: equal keys, equal choices. */
    private fun filterKey(pair: SyncPair) = (listOf(if (pair.hidden) "hidden" else "visible") + pair.ignore).joinToString("\n")

    /** One pair's watcher, timers and runs. */
    private class Worker(val pair: SyncPair) {
        private var watcher: Watcher? = null
        private var periodic: Job? = null
        private var debounce: Job? = null
        private val running = AtomicBoolean(false)
        @Volatile private var dirty = false

        fun start() {
            watcher = Watcher(File(pair.local), include(pair)) { changed() }.also { it.start() }
            periodic = scope.launch {
                while (isActive) {
                    delay(pair.interval * 1000L)
                    request(0)
                }
            }
            request(0)
        }

        fun stop() {
            watcher?.stop()
            periodic?.cancel()
            debounce?.cancel()
        }

        private fun changed() {
            if (running.get()) dirty = true else request(3) // let a burst of saves settle first
        }

        @Synchronized
        fun request(seconds: Int, force: Boolean = false) {
            debounce?.cancel()
            debounce = scope.launch {
                delay(seconds * 1000L)
                scope.launch { runSync(force) } // not cancelled by the next request
            }
        }

        private fun runSync(force: Boolean) {
            if (!running.compareAndSet(false, true)) {
                dirty = true
                return
            }
            try {
                sync(force)
            } catch (failure: Exception) {
                setStatus(pair.name) { it.copy(state = PairStatus.State.Error, error = failure.message ?: failure.toString()) }
            } finally {
                running.set(false)
            }
            if (dirty) {
                // Files written by the sync itself show up as changes; another run settles them.
                dirty = false
                request(3)
            }
        }

        private fun sync(force: Boolean) {
            val name = pair.name
            val account = _config.value.account
            val password = Secrets.load(app)
            if (account == null || password == null) {
                setStatus(name) { it.copy(state = PairStatus.State.Error, error = "No account: sign in first.") }
                return
            }
            if (!_online.value) {
                setStatus(name) { it.copy(state = PairStatus.State.Offline) }
                return
            }
            val stateDir = Store.stateDir(app, name)
            val remote = WebDav(account.urlFor(pair.remote), account.user, password, include(pair))
                .apply { useListingCache(File(stateDir, "listing.json"), filterKey(pair)) }
            val report = local.navette.sync.run(File(pair.local), stateDir, remote, Options(
                include = include(pair),
                allowMassDelete = force,
                identity = pair.local + "\n" + account.urlFor(pair.remote).trimEnd('/'),
                trash = { file, path -> Trash.move(app, name, file, path) },
                progress = { p ->
                    p.event?.let { Journal.add(name, listOf(it)) } // live, file by file
                    setStatus(name) {
                        it.copy(state = if (p.phase == Progress.Phase.Listing) PairStatus.State.Listing else PairStatus.State.Syncing,
                            done = p.done, total = p.total, path = p.path, bytes = p.bytes, size = p.size, action = p.action)
                    }
                },
            ))
            Journal.add(name, report.notices.map { Event(Event.Kind.Info, "", it) })
            // Symbolic links are left out on every run: each goes in the log once.
            synchronized(loggedLinks) {
                val logged = loggedLinks[name].orEmpty()
                Journal.add(name, report.links.filter { it !in logged }.map { Event(Event.Kind.Info, it, "symbolic link, not synced") })
                if (report.error.isEmpty() || report.links.isNotEmpty()) loggedLinks[name] = report.links.toList()
            }
            findConflicts(pair)
            setStatus(name) {
                when {
                    report.massDelete -> it.copy(state = PairStatus.State.Stopped, error = report.error)
                    report.error.isNotEmpty() -> it.copy(state = PairStatus.State.Error, error = report.error)
                    else -> it.copy(state = PairStatus.State.Idle, error = "", lastSync = System.currentTimeMillis())
                }.copy(done = 0, total = 0, path = "", bytes = 0, size = 0, action = Progress.Action.None)
            }
            if (report.error.isNotEmpty() && !report.massDelete && pair.interval > 30) request(30)
        }
    }
}

/**
 * Files deleted on the server leave this phone through Navette's trash, in the app's folder
 * on shared storage (Android/data/local.navette.android/files/Trash), kept for 30 days.
 */
object Trash {
    private const val DAYS = 30L

    fun folder(context: Context) = File(context.getExternalFilesDir(null), "Trash")

    fun move(context: Context, pair: String, file: File, path: String): Boolean {
        if (!file.exists()) return false
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss"))
        val target = File(folder(context), "$stamp/$pair/$path")
        target.parentFile?.mkdirs()
        if (file.renameTo(target)) return true
        return runCatching { file.copyTo(target, overwrite = true); file.delete() }.getOrDefault(false)
    }

    fun purge(context: Context) {
        val limit = System.currentTimeMillis() - DAYS * 24 * 3600 * 1000
        folder(context).listFiles()?.filter { it.lastModified() < limit }?.forEach { it.deleteRecursively() }
    }
}
