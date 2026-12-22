package local.navette.android

import android.content.Context
import android.os.Bundle
import local.escale.integration.EscaleProvider

/** Sync for Escale: `status` of every folder, and `sync` to check them all now. */
class ShareWithEscale : EscaleProvider() {
    override fun answer(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? {
        Hub.init(context)
        return when (method) {
            "status" -> status()
            "sync" -> sync(context)
            else -> null
        }
    }

    /**
     * Syncs through the service, so the system lets a long run finish. It normally runs already; where
     * the system refuses to start it from here, `started` is false and Navette has to be opened.
     */
    private fun sync(context: Context): Bundle {
        if (!Hub.watching) runCatching { SyncService.start(context) }.onFailure { return started(false) }
        val started = Hub.config.value.account != null
        if (started) Hub.syncAll()
        return started(started)
    }

    private fun started(yes: Boolean) = Bundle().apply { putBoolean("started", yes) }

    /** `ready` is false until an account is set up. */
    private fun status() = Bundle().apply {
        val config = Hub.config.value
        val pairs = config.pairs
        val status = pairs.map { Hub.status.value[it.name] ?: PairStatus() }
        putBoolean("ready", config.account != null)
        putBoolean("online", Hub.online.value)
        putStringArray("names", Array(pairs.size) { pairs[it].name })
        putStringArray("states", Array(pairs.size) { status[it].state.name.lowercase() })
        putStringArray("errors", Array(pairs.size) { status[it].error })
        putLongArray("lastSync", LongArray(pairs.size) { status[it].lastSync })
        putIntArray("done", IntArray(pairs.size) { status[it].done })
        putIntArray("total", IntArray(pairs.size) { status[it].total })
        putIntArray("conflicts", IntArray(pairs.size) { Hub.conflicts.value[pairs[it].name].orEmpty().size })
    }
}
