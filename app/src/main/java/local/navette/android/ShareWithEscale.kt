package local.navette.android

import android.content.Context
import android.os.Bundle
import local.escale.integration.EscaleProvider

/**
 * Sync for Escale: `status` of every folder, `sync` to check them all now, and `pairs`, the folder
 * pairs for Escale's own folder sync to take over. Never a password.
 */
class ShareWithEscale : EscaleProvider() {
    override fun answer(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? {
        Hub.init(context)
        return when (method) {
            "status" -> status()
            "sync" -> sync(context)
            "pairs" -> pairs()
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

    /**
     * The account's address and user (not its password) and every pair: name, local folder, remote
     * folder under the account, check interval in seconds, hidden files, leave-out patterns (one
     * string per pair, one pattern per line) and whether it is paused.
     */
    private fun pairs() = Bundle().apply {
        val config = Hub.config.value
        val pairs = config.pairs
        putBoolean("ready", config.account != null)
        putString("url", config.account?.url.orEmpty())
        putString("user", config.account?.user.orEmpty())
        putStringArray("names", Array(pairs.size) { pairs[it].name })
        putStringArray("locals", Array(pairs.size) { pairs[it].local })
        putStringArray("remotes", Array(pairs.size) { pairs[it].remote })
        putIntArray("intervals", IntArray(pairs.size) { pairs[it].interval })
        putBooleanArray("hidden", BooleanArray(pairs.size) { pairs[it].hidden })
        putStringArray("ignores", Array(pairs.size) { pairs[it].ignore.joinToString("\n") })
        putBooleanArray("paused", BooleanArray(pairs.size) { pairs[it].paused })
    }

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
