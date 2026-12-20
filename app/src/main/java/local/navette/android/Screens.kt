package local.navette.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import local.navette.sync.Progress
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import local.navette.sync.Conflict

/** What the hero card says about one pair. */
private data class Hero(val mood: Mood, val title: String, val body: String, val progress: Float?)

private fun heroOf(pair: SyncPair, status: PairStatus, now: Long, named: Boolean): Hero {
    val name = if (named) " ${pair.name}" else ""
    return when {
        pair.paused -> Hero(Mood.Paused, "Paused", "Navette is not watching ${if (named) pair.name else "this folder"}.", null)
        status.state == PairStatus.State.Listing -> Hero(Mood.Busy, "Checking$name", "Looking for changes on both sides", null)
        status.state == PairStatus.State.Syncing -> Hero(Mood.Busy, "Syncing$name",
            "File ${status.done + 1} of ${status.total}\n${status.path}" + transfer(status), status.fraction)
        status.state == PairStatus.State.Stopped -> Hero(Mood.Problem, "Stopped to protect your files", status.error, null)
        status.state == PairStatus.State.Error -> Hero(Mood.Problem, "Something went wrong", status.error, null)
        status.state == PairStatus.State.Offline -> Hero(Mood.Offline, "Offline", "Syncing resumes when the network is back.", null)
        status.lastSync == 0L -> Hero(Mood.Waiting, "Not synced yet", "The first sync starts in a moment.", null)
        else -> Hero(Mood.Good, "Up to date", "Last sync ${ago(status.lastSync, now)}", null)
    }
}

/** "34.0 MB of 96.0 MB" under the file name while a big file moves. */
private fun transfer(status: PairStatus) =
    if (status.size >= 1024 * 1024 && status.bytes > 0) "\n${bytes(status.bytes)} of ${bytes(status.size)}" else ""

private fun bytes(n: Long) = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / 1073741824.0)
    n >= 1L shl 20 -> "%.1f MB".format(n / 1048576.0)
    else -> "${n / 1024} kB"
}

private fun emptyText(busy: Boolean) =
    if (busy) "Nothing needed to move so far:\nthe files match the server" else "Nothing has moved yet"

/** The file being worked on right now, at the top of the activity. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NowRow(pair: String?, status: PairStatus, shape: Shape, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val (icon, verb) = when (status.action) {
        Progress.Action.Downloading -> R.drawable.sym_cloud_download_fill1 to "Downloading"
        Progress.Action.Uploading -> R.drawable.sym_cloud_upload_fill1 to "Uploading"
        Progress.Action.Merging -> R.drawable.sym_merge to "Merging changes from both sides"
        Progress.Action.Deleting -> R.drawable.sym_delete_fill1 to "Deleting"
        Progress.Action.Comparing -> R.drawable.sym_sync to "Comparing with the server"
        Progress.Action.None -> R.drawable.sym_sync to "Working"
    }
    Surface(modifier.fillMaxWidth(), shape = shape, color = c.primaryContainer, contentColor = c.onPrimaryContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(40.dp)) }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(status.path.substringAfterLast('/'), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Sym(icon, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(verb + transfer(status).replace("\n", " · "), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val place = listOfNotNull(pair, status.path.substringBeforeLast('/', "").ifEmpty { null }).joinToString(" › ")
                    if (place.isNotEmpty()) Text(place, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (status.size >= 1024 * 1024) {
                Spacer(Modifier.size(10.dp))
                LinearWavyProgressIndicator({ status.bytes.toFloat() / status.size }, Modifier.fillMaxWidth())
            }
        }
    }
}

// ---------------------------------------------------------------- home

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(go: (Screen) -> Unit) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val status by Hub.status.collectAsStateWithLifecycle()
    val online by Hub.online.collectAsStateWithLifecycle()
    val log by Journal.entries.collectAsStateWithLifecycle()
    val conflicts by Hub.conflicts.collectAsStateWithLifecycle()
    val now = now()
    val context = androidx.compose.ui.platform.LocalContext.current
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val list = rememberLazyListState()
    val atTop by remember { derivedStateOf { list.firstVisibleItemIndex == 0 } }

    val heroes = config.pairs.map { it to heroOf(it, status[it.name] ?: PairStatus(), now, named = true) }
    val hero = heroes.firstOrNull { it.second.mood == Mood.Busy }?.second
        ?: (if (!online && config.pairs.isNotEmpty()) Hero(Mood.Offline, "Offline", "Syncing resumes when the network is back.", null) else null)
        ?: heroes.firstOrNull { it.second.mood == Mood.Problem }?.let { (pair, h) -> h.copy(title = "${pair.name} needs attention") }
        ?: when {
            config.pairs.isEmpty() -> Hero(Mood.Waiting, "No folders yet", "Add a folder to start syncing.", null)
            heroes.all { it.second.mood == Mood.Paused } -> Hero(Mood.Paused, "Paused", "Every folder is paused.", null)
            else -> {
                val last = config.pairs.maxOf { status[it.name]?.lastSync ?: 0L }
                val count = config.pairs.count { !it.paused }
                Hero(Mood.Good, "Everything is up to date",
                    "$count ${if (count == 1) "folder" else "folders"}" + if (last > 0) " · last sync ${ago(last, now)}" else "", null)
            }
        }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Navette") },
                subtitle = { Text(config.account?.let { "${it.user} · ${it.url.substringAfter("://").substringBefore('/')}" } ?: "") },
                actions = {
                    IconButton(onClick = { Hub.syncAll() }) { Sym(R.drawable.sym_sync, "Sync all") }
                    IconButton(onClick = { go(Screen.Account) }) { Sym(R.drawable.sym_account_circle, "Account") }
                },
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { go(Screen.Edit(null)) },
                expanded = atTop,
                icon = { Sym(R.drawable.sym_add, if (atTop) null else "Add folder") },
                text = { Text("Add folder") },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 96.dp)) {
            item(key = "hero") { HeroCard(hero.mood, hero.title, hero.body, hero.progress, Modifier.animateItem()) }
            item(key = "permissions") { PermissionsCard(Modifier.padding(top = 12.dp)) }
            if (config.pairs.isNotEmpty()) item(key = "folders") { SectionTitle("Folders") }
            items(config.pairs.size, key = { "pair-" + config.pairs[it].name }) { index ->
                val pair = config.pairs[index]
                PairRow(pair, status[pair.name] ?: PairStatus(), conflicts[pair.name].orEmpty().size, now, segment(index, config.pairs.size),
                    Modifier.padding(bottom = 2.dp).animateItem()) { go(Screen.Pair(pair.name)) }
            }
            item(key = "activity") { SectionTitle("Activity") }
            val working = config.pairs.mapNotNull { pair -> status[pair.name]?.takeIf { it.state == PairStatus.State.Syncing }?.let { pair.name to it } }
            working.forEachIndexed { index, (name, now) ->
                item(key = "now-$name") { NowRow(name.takeIf { config.pairs.size > 1 }, now, segment(index, working.size), Modifier.padding(bottom = 2.dp)) }
            }
            if (log.isEmpty()) item(key = "empty") { Empty(R.drawable.sym_history, emptyText(working.isNotEmpty())) }
            activity(context, log, showPair = config.pairs.size > 1, now = now)
        }
    }
}

/** A pair in the home list: folder badge, name, where it syncs, its state and progress. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PairRow(pair: SyncPair, status: PairStatus, conflicts: Int, now: Long, shape: Shape, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val hero = heroOf(pair, status, now, named = false)
    val (dot, line) = when (hero.mood) {
        Mood.Busy -> c.primary to if (status.state == PairStatus.State.Syncing) "File ${status.done + 1} of ${status.total}" + transfer(status).replace('\n', ' ') else "Checking for changes"
        Mood.Good -> c.tertiary to "Up to date · ${ago(status.lastSync, now)}"
        Mood.Problem -> c.error to status.error
        else -> c.outline to hero.title
    }
    Card(modifier.fillMaxWidth().clickable(onClick = onClick), shape = shape,
        colors = CardDefaults.cardColors(containerColor = c.surfaceContainer)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(if (pair.paused) R.drawable.sym_pause else R.drawable.sym_folder_fill1, c.secondaryContainer,
                    c.onSecondaryContainer, MaterialShapes.Square.toShape(), 48.dp, 26.dp)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(pair.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("${shortPath(pair.local)}  ⇄  /${pair.remote}", style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                        Spacer(Modifier.width(6.dp))
                        Text(line, style = MaterialTheme.typography.labelLarge, color = if (hero.mood == Mood.Problem) c.error else c.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (conflicts > 0) {
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Sym(R.drawable.sym_file_copy_fill1, null, Modifier.size(16.dp), tint = c.tertiary)
                            Spacer(Modifier.width(6.dp))
                            Text(conflictCount(conflicts), style = MaterialTheme.typography.labelLarge, color = c.tertiary)
                        }
                    }
                }
                Sym(R.drawable.sym_chevron_right, null, tint = c.onSurfaceVariant)
            }
            if (hero.mood == Mood.Busy) {
                Spacer(Modifier.size(12.dp))
                if (hero.progress != null) LinearWavyProgressIndicator({ hero.progress }, Modifier.fillMaxWidth())
                else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

// ---------------------------------------------------------------- one pair

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PairScreen(name: String, go: (Screen) -> Unit, back: () -> Unit) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val status by Hub.status.collectAsStateWithLifecycle()
    val log by Journal.entries.collectAsStateWithLifecycle()
    val conflicts by Hub.conflicts.collectAsStateWithLifecycle()
    val now = now()
    val context = androidx.compose.ui.platform.LocalContext.current
    val pair = config.pairs.firstOrNull { it.name == name } ?: return back()
    val pending = conflicts[name].orEmpty()
    var settle by remember { mutableStateOf<Pair<Conflict, Boolean>?>(null) } // a conflict, and whether to use the copy
    val state = status[name] ?: PairStatus()
    val hero = heroOf(pair, state, now, named = false)
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmForce by remember { mutableStateOf(false) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(modifier = Modifier.nestedScroll(scroll.nestedScrollConnection), topBar = {
        LargeFlexibleTopAppBar(
            title = { Text(pair.name) },
            subtitle = { Text("${shortPath(pair.local)}  ⇄  /${pair.remote}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = back) { Sym(R.drawable.sym_arrow_back, "Back") } },
            actions = {
                IconButton(onClick = { go(Screen.Edit(name)) }) { Sym(R.drawable.sym_edit, "Edit") }
                IconButton(onClick = { confirmRemove = true }) { Sym(R.drawable.sym_delete, "Remove") }
            },
            scrollBehavior = scroll,
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 24.dp)) {
            item(key = "hero") { HeroCard(hero.mood, hero.title, hero.body, hero.progress) }
            item(key = "actions") {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { Hub.syncNow(name) }, enabled = !pair.paused, modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp), contentPadding = ButtonDefaults.MediumContentPadding) {
                        Sym(R.drawable.sym_sync, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sync now")
                    }
                    FilledTonalButton(onClick = { Hub.setPaused(name, !pair.paused) }, modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp), contentPadding = ButtonDefaults.MediumContentPadding) {
                        Sym(if (pair.paused) R.drawable.sym_play_arrow else R.drawable.sym_pause, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (pair.paused) "Resume" else "Pause")
                    }
                }
                if (state.state == PairStatus.State.Stopped) {
                    OutlinedButton(onClick = { confirmForce = true }, Modifier.fillMaxWidth().padding(top = 8.dp),
                        shape = RoundedCornerShape(16.dp)) {
                        Sym(R.drawable.sym_bolt, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Force the sync")
                    }
                }
            }
            if (pending.isNotEmpty()) {
                item(key = "conflicts") { SectionTitle(conflictCount(pending.size)) }
                items(pending.size, key = { "conflict-" + pending[it].copy }) { index ->
                    ConflictRow(pending[index], segment(index, pending.size), Modifier.padding(bottom = 2.dp).animateItem()) { useCopy ->
                        settle = pending[index] to useCopy
                    }
                }
            }
            item(key = "title") { SectionTitle("Activity") }
            val mine = log.filter { it.pair == name }
            if (state.state == PairStatus.State.Syncing) item(key = "now") { NowRow(null, state, segment(0, 1), Modifier.padding(bottom = 2.dp)) }
            if (mine.isEmpty()) item(key = "empty") { Empty(R.drawable.sym_history, emptyText(state.state == PairStatus.State.Syncing)) }
            activity(context, mine, showPair = false, now = now, limit = 1000)
        }
    }
    if (confirmRemove) {
        AlertDialog(onDismissRequest = { confirmRemove = false },
            icon = { Sym(R.drawable.sym_delete, null) },
            title = { Text("Stop syncing ${pair.name}?") },
            text = { Text("Navette forgets this folder. Its files stay on the phone and on the server.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; Hub.removePair(name); back() }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } })
    }
    settle?.let { (conflict, useCopy) ->
        val copy = conflict.copy.substringAfterLast('/')
        val original = conflict.original.substringAfterLast('/')
        AlertDialog(onDismissRequest = { settle = null },
            icon = { Sym(R.drawable.sym_file_copy_fill1, null) },
            title = { Text(if (useCopy) "Use the copy?" else "Keep the file?") },
            text = {
                Text(if (useCopy) "“$copy” takes the place of “$original”, which goes to Navette's trash. The next sync " +
                    "carries this to the server and your other devices."
                else "“$original” stays as it is and the copy goes to Navette's trash. The next sync deletes the copy " +
                    "on the server and your other devices.")
            },
            confirmButton = { TextButton(onClick = { settle = null; Hub.resolve(name, conflict, useCopy) }) { Text(if (useCopy) "Use copy" else "Keep file") } },
            dismissButton = { TextButton(onClick = { settle = null }) { Text("Cancel") } })
    }
    if (confirmForce) {
        AlertDialog(onDismissRequest = { confirmForce = false },
            icon = { Sym(R.drawable.sym_warning, null) },
            title = { Text("Delete that many files?") },
            text = { Text("${state.error.substringBefore(". Check")}. Check both sides first: the deletions will be carried out.") },
            confirmButton = { TextButton(onClick = { confirmForce = false; Hub.syncNow(name, force = true) }) { Text("Sync anyway") } },
            dismissButton = { TextButton(onClick = { confirmForce = false }) { Text("Cancel") } })
    }
}

private fun conflictCount(count: Int) = if (count == 1) "1 conflict to settle" else "$count conflicts to settle"

/** A conflict copy waiting to be settled: which file it belongs to, and the two ways out. */
@Composable
private fun ConflictRow(conflict: Conflict, shape: Shape, modifier: Modifier = Modifier, settle: (useCopy: Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = shape, color = c.surfaceContainer) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(R.drawable.sym_file_copy_fill1, c.tertiaryContainer, c.onTertiaryContainer)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(conflict.copy.substringAfterLast('/'), style = MaterialTheme.typography.bodyLarge, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text("Another version of ${conflict.original.substringAfterLast('/')}", style = MaterialTheme.typography.bodyMedium,
                        color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    conflict.copy.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium, color = c.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = { settle(false) }) { Text("Keep file") }
                FilledTonalButton(onClick = { settle(true) }) { Text("Use copy") }
            }
        }
    }
}
