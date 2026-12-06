package local.navette.android

import android.Manifest
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.navette.sync.Event
import local.navette.sync.WebDav
import java.io.File

// ---------------------------------------------------------------- account

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountScreen(first: Boolean, onDone: () -> Unit, onBack: (() -> Unit)?) {
    val current = Hub.config.collectAsStateWithLifecycle().value.account
    var server by remember { mutableStateOf(current?.url ?: "") }
    var user by remember { mutableStateOf(current?.user ?: "") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (first) "Welcome to Navette" else "Account") }, navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        })
    }) { padding ->
        Column(Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (first) {
                Text("Navette keeps folders on this phone in two-way sync with a WebDAV server, such as Nextcloud, " +
                    "and reacts to every change.", style = MaterialTheme.typography.bodyLarge)
            }
            OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Server") },
                placeholder = { Text("cloud.example.org") }, singleLine = true,
                supportingText = { Text("A Nextcloud server, or the full WebDAV address of a folder") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("User") }, singleLine = true)
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(),
                label = { Text(if (current != null) "App password (leave empty to keep)" else "App password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                supportingText = { Text("Make one in the server's security settings") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            Button(enabled = !busy && server.isNotBlank() && user.isNotBlank(), onClick = {
                busy = true
                error = ""
                scope.launch {
                    val url = webDavAddress(server, user.trim())
                    val secret = password.ifEmpty { Secrets.load(Hub.appContext()) ?: "" }
                    val result = withContext(Dispatchers.IO) {
                        runCatching { WebDav(url, user.trim(), secret) { true }.check() }
                    }
                    busy = false
                    result.onSuccess {
                        Hub.saveAccount(Account(url, user.trim()), secret)
                        onDone()
                    }.onFailure { error = it.message ?: "Could not connect." }
                }
            }) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Connect")
            }
        }
    }
}

// ---------------------------------------------------------------- home

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(go: (Screen) -> Unit) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val status by Hub.status.collectAsStateWithLifecycle()
    val online by Hub.online.collectAsStateWithLifecycle()
    val log by Journal.entries.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Navette") }, actions = {
                IconButton(onClick = { Hub.syncAll() }) { Icon(Icons.Default.Refresh, "Sync all") }
                IconButton(onClick = { go(Screen.Account) }) { Icon(Icons.Default.Person, "Account") }
            })
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { go(Screen.Edit(null)) }) { Icon(Icons.Default.Add, "Add a folder") }
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 88.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { PermissionsCard() }
            if (!online) item { Notice(Icons.Default.Warning, "Offline: syncing resumes when the network is back.") }
            if (config.pairs.isEmpty()) {
                item { Notice(Icons.Default.Info, "No folders yet. Add one with the + button.") }
            }
            items(config.pairs, key = { it.name }) { pair ->
                PairCard(pair, status[pair.name] ?: PairStatus()) { go(Screen.Pair(pair.name)) }
            }
            item {
                Text("Activity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            }
            if (log.isEmpty()) item { Text("Nothing has moved yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(log.asReversed().take(200)) { LogRow(it, showPair = config.pairs.size > 1) }
        }
    }
}

@Composable
private fun Notice(icon: ImageVector, text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null)
            Spacer(Modifier.width(12.dp))
            Text(text)
        }
    }
}

/** The three settings Navette needs, each with a button, until all are given. */
@Composable
private fun PermissionsCard() {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose {}
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val files = remember(tick) { Permissions.files() }
    val battery = remember(tick) { Permissions.battery(context) }
    val notifications = remember(tick) { Permissions.notifications(context) }
    if (files && battery && notifications) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Navette needs a few permissions", style = MaterialTheme.typography.titleMedium)
            if (!files) Need("All files access, to read and write the folders you sync") {
                context.startActivity(Permissions.filesIntent(context))
            }
            if (!battery) Need("No battery restrictions, to sync on every change like the desktop") {
                context.startActivity(Permissions.batteryIntent(context))
            }
            if (!notifications) Need("Notifications, to show the sync status") {
                notify.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

@Composable
private fun Need(text: String, action: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f))
        TextButton(onClick = action) { Text("Allow") }
    }
}

@Composable
private fun stateText(pair: SyncPair, status: PairStatus): Pair<String, Color> {
    val colors = MaterialTheme.colorScheme
    return when (status.state) {
        PairStatus.State.Paused -> "Paused" to colors.onSurfaceVariant
        PairStatus.State.Listing -> "Checking for changes" to colors.primary
        PairStatus.State.Syncing -> "Syncing ${status.done} of ${status.total}" to colors.primary
        PairStatus.State.Offline -> "Waiting for the network" to colors.onSurfaceVariant
        PairStatus.State.Error -> status.error to colors.error
        PairStatus.State.Stopped -> status.error to colors.error
        PairStatus.State.Idle -> (if (status.lastSync == 0L) "Not synced yet"
        else "Synced ${DateUtils.getRelativeTimeSpanString(status.lastSync)}") to colors.onSurfaceVariant
    }.let { (text, color) -> (if (pair.paused) "Paused" else text) to color }
}

@Composable
private fun PairCard(pair: SyncPair, status: PairStatus, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp)) {
            Text(pair.name, style = MaterialTheme.typography.titleMedium)
            Text("${shortPath(pair.local)}  ⇄  ${pair.remote.ifEmpty { "/" }}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            val (text, color) = stateText(pair, status)
            Text(text, color = color, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (status.state == PairStatus.State.Syncing && status.total > 0) {
                LinearProgressIndicator({ status.done.toFloat() / status.total }, Modifier.fillMaxWidth().padding(top = 8.dp))
            } else if (status.state == PairStatus.State.Listing) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
}

/** One activity line, coloured like the desktop: new, changed, deleted, merged, error. */
@Composable
private fun LogRow(entry: LogEntry, showPair: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (icon, color, verb) = when (entry.kind) {
        Event.Kind.Upload -> Triple(Icons.Default.KeyboardArrowUp, if (entry.created) colors.tertiary else colors.primary,
            if (entry.created) "New on the server" else "Sent")
        Event.Kind.Download -> Triple(Icons.Default.KeyboardArrowDown, if (entry.created) colors.tertiary else colors.primary,
            if (entry.created) "New here" else "Received")
        Event.Kind.DeletedHere -> Triple(Icons.Default.Delete, colors.error, "Deleted here")
        Event.Kind.DeletedThere -> Triple(Icons.Default.Delete, colors.error, "Deleted on the server")
        Event.Kind.Merged -> Triple(Icons.Default.Check, colors.secondary, "Merged")
        Event.Kind.Conflict -> Triple(Icons.Default.Warning, colors.secondary, "Kept both")
        Event.Kind.Error -> Triple(Icons.Default.Clear, colors.error, "Error")
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, verb, tint = color, modifier = Modifier.size(20.dp).padding(top = 2.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.path, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = listOfNotNull(
                verb.takeIf { entry.detail.isEmpty() || entry.kind == Event.Kind.DeletedHere } ?: entry.detail,
                entry.pair.takeIf { showPair },
                DateUtils.getRelativeTimeSpanString(entry.time).toString(),
            ).joinToString(" · ")
            Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

private fun shortPath(path: String): String {
    val root = Environment.getExternalStorageDirectory().path
    return if (path == root) "Phone" else if (path.startsWith("$root/")) path.removePrefix("$root/") else path
}

// ---------------------------------------------------------------- one pair

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(name: String, go: (Screen) -> Unit, back: () -> Unit) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val status by Hub.status.collectAsStateWithLifecycle()
    val log by Journal.entries.collectAsStateWithLifecycle()
    val pair = config.pairs.firstOrNull { it.name == name } ?: return back()
    val state = status[name] ?: PairStatus()
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmForce by remember { mutableStateOf(false) }
    Scaffold(topBar = {
        TopAppBar(title = { Text(pair.name) },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = { go(Screen.Edit(name)) }) { Icon(Icons.Default.Edit, "Edit") }
                IconButton(onClick = { confirmRemove = true }) { Icon(Icons.Default.Delete, "Remove") }
            })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 16.dp)) {
            item {
                PairCard(pair, state) {}
                Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !pair.paused, onClick = { Hub.syncNow(name) }) {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sync")
                    }
                    OutlinedButton(onClick = { Hub.setPaused(name, !pair.paused) }) {
                        Text(if (pair.paused) "Resume" else "Pause")
                    }
                    if (state.state == PairStatus.State.Stopped) {
                        OutlinedButton(onClick = { confirmForce = true }) { Text("Force") }
                    }
                }
                HorizontalDivider()
                Text("Activity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 12.dp))
            }
            val mine = log.filter { it.pair == name }.asReversed()
            if (mine.isEmpty()) item { Text("Nothing has moved yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(mine.take(500)) { LogRow(it, showPair = false) }
        }
    }
    if (confirmRemove) {
        AlertDialog(onDismissRequest = { confirmRemove = false },
            title = { Text("Stop syncing ${pair.name}?") },
            text = { Text("Navette forgets this folder. Its files stay on the phone and on the server.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; Hub.removePair(name); back() }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } })
    }
    if (confirmForce) {
        AlertDialog(onDismissRequest = { confirmForce = false },
            title = { Text("Delete that many files?") },
            text = { Text("${state.error.substringBefore(". Check")}. Check both sides first: the deletions will be carried out.") },
            confirmButton = { TextButton(onClick = { confirmForce = false; Hub.syncNow(name, force = true) }) { Text("Sync anyway") } },
            dismissButton = { TextButton(onClick = { confirmForce = false }) { Text("Cancel") } })
    }
}

// ---------------------------------------------------------------- add or edit a pair

/** /storage/emulated/0/Documents from the folder picker's content:// tree address. */
private fun treePath(uri: Uri): String? {
    val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    val volume = id.substringBefore(':')
    val relative = id.substringAfter(':', "")
    val root = if (volume == "primary") Environment.getExternalStorageDirectory().path else "/storage/$volume"
    return if (relative.isEmpty()) root else "$root/$relative"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditScreen(name: String?, onDone: (String?) -> Unit, back: () -> Unit) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val existing = config.pairs.firstOrNull { it.name == name }
    var pairName by remember { mutableStateOf(existing?.name ?: "") }
    var local by remember { mutableStateOf(existing?.local ?: "") }
    var remote by remember { mutableStateOf(existing?.remote ?: "") }
    var interval by remember { mutableStateOf((existing?.interval ?: 120).toString()) }
    var hidden by remember { mutableStateOf(existing?.hidden ?: false) }
    var ignore by remember { mutableStateOf(existing?.ignore?.joinToString(", ") ?: "") }
    var browsing by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let(::treePath)?.let {
            local = it
            if (pairName.isBlank()) pairName = File(it).name
        }
    }
    val taken = pairName.trim() != name && config.pairs.any { it.name == pairName.trim() }
    val badName = pairName.isBlank() || '/' in pairName || taken
    val valid = !badName && local.isNotBlank() && (interval.toIntOrNull() ?: 0) >= 30
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (existing == null) "Add a folder" else "Edit ${existing.name}") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                TextButton(enabled = valid, onClick = {
                    val pair = SyncPair(pairName.trim(), local, remote.trim('/'), interval.toInt(), hidden,
                        ignore.split(',').map { it.trim() }.filter { it.isNotEmpty() }, existing?.paused ?: false)
                    Hub.savePair(existing?.name, pair)
                    onDone(pair.name)
                }) { Text("Save") }
            })
    }) { padding ->
        Column(Modifier.padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(local, {}, Modifier.fillMaxWidth(), readOnly = true, label = { Text("Folder on this phone") },
                trailingIcon = { TextButton(onClick = { pick.launch(null) }) { Text("Choose") } })
            OutlinedTextField("/" + remote, {}, Modifier.fillMaxWidth(), readOnly = true, label = { Text("Folder on the server") },
                trailingIcon = { TextButton(onClick = { browsing = true }) { Text("Choose") } })
            OutlinedTextField(pairName, { pairName = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                isError = pairName.isNotEmpty() && badName,
                supportingText = { if (taken) Text("Another folder has this name") })
            OutlinedTextField(interval, { interval = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
                label = { Text("Check the server every (seconds)") }, singleLine = true,
                supportingText = { Text("Changes on this phone sync right away; this is for changes on the server. At least 30.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(ignore, { ignore = it }, Modifier.fillMaxWidth(), label = { Text("Leave out") },
                placeholder = { Text("*.tmp, node_modules") },
                supportingText = { Text("Patterns separated by commas; * and ? match any text and any character") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Hidden files")
                    Text("Sync files and folders whose name starts with a dot", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(hidden, { hidden = it })
            }
        }
    }
    if (browsing) {
        RemoteBrowser(start = remote, onPick = {
            remote = it
            if (pairName.isBlank() && it.isNotEmpty()) pairName = it.substringAfterLast('/')
            browsing = false
        }, onDismiss = { browsing = false })
    }
}

/** Walks the server's folders, starting from the account's root. */
@Composable
private fun RemoteBrowser(start: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val account = Hub.config.collectAsStateWithLifecycle().value.account ?: return
    var path by remember { mutableStateOf(start) }
    var folders by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(path) {
        folders = null
        error = ""
        withContext(Dispatchers.IO) {
            runCatching {
                WebDav(account.url, account.user, Secrets.load(Hub.appContext()) ?: "") { true }.folders(path)
            }
        }.onSuccess { folders = it }.onFailure { error = it.message ?: "Could not list the folders." }
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("/" + path, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                if (path.isNotEmpty()) {
                    ListItem(headlineContent = { Text("Up") }, leadingContent = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) },
                        modifier = Modifier.clickable { path = path.substringBeforeLast('/', "") })
                } else {
                    ListItem(headlineContent = { Text("Your files") }, leadingContent = { Icon(Icons.Default.Home, null) })
                }
                when {
                    error.isNotEmpty() -> Text(error, color = MaterialTheme.colorScheme.error)
                    folders == null -> CircularProgressIndicator(Modifier.padding(16.dp))
                    folders!!.isEmpty() -> Text("No folders inside.", Modifier.padding(16.dp))
                    else -> LazyColumn(Modifier.height(320.dp)) {
                        items(folders!!) { folder ->
                            ListItem(headlineContent = { Text(folder.substringAfterLast('/')) },
                                leadingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                                modifier = Modifier.clickable { path = folder })
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(path) }) { Text("Use this folder", fontWeight = FontWeight.Medium) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
