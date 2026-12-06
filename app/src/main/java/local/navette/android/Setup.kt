package local.navette.android

import android.Manifest
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.toShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.navette.sync.WebDav
import java.io.File

// ---------------------------------------------------------------- account

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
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
        TopAppBar(title = { if (!first) Text("Account") }, navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) { Sym(R.drawable.sym_arrow_back, "Back") }
        })
    }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(112.dp).clip(MaterialShapes.Cookie9Sided.toShape())
                    .background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(150.dp))
                }
                Text(if (first) "Welcome to Navette" else "Your server", Modifier.padding(top = 16.dp),
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                Text("Keeps folders on this phone in two-way sync with a WebDAV server, such as Nextcloud, " +
                    "and reacts to every change.", Modifier.padding(top = 8.dp), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Server") },
                leadingIcon = { Sym(R.drawable.sym_cloud) },
                placeholder = { Text("cloud.example.org") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                supportingText = { Text("A Nextcloud server, or the full WebDAV address of a folder") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("User") }, singleLine = true,
                leadingIcon = { Sym(R.drawable.sym_account_circle) }, shape = RoundedCornerShape(16.dp))
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(),
                label = { Text(if (current != null) "App password (empty keeps it)" else "App password") },
                leadingIcon = { Sym(R.drawable.sym_block) }, shape = RoundedCornerShape(16.dp),
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                supportingText = { Text("Make one in the server's security settings") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (error.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(16.dp)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Sym(R.drawable.sym_error, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.width(12.dp))
                        Text(error, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
            Button(enabled = !busy && server.isNotBlank() && user.isNotBlank(), modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(28.dp), onClick = {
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
                if (busy) LoadingIndicator(Modifier.size(32.dp), color = MaterialTheme.colorScheme.onPrimary)
                else Text("Connect", style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ---------------------------------------------------------------- permissions

/** The three settings Navette needs, each with a button, until all are given. */
@Composable
fun PermissionsCard(modifier: Modifier = Modifier) {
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
    Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(vertical = 12.dp)) {
            Text("Navette needs a few permissions", Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (!files) Need(R.drawable.sym_folder_open, "All files access", "To read and write the folders you sync") {
                context.startActivity(Permissions.filesIntent(context))
            }
            if (!battery) Need(R.drawable.sym_battery_charging_full, "No battery restrictions", "To sync on every change, like the desktop") {
                context.startActivity(Permissions.batteryIntent(context))
            }
            if (!notifications) Need(R.drawable.sym_notifications, "Notifications", "To show the sync status") {
                notify.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

@Composable
private fun Need(icon: Int, title: String, text: String, action: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(text) },
        leadingContent = { Sym(icon) },
        trailingContent = { FilledTonalButton(onClick = action) { Text("Allow") } },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    )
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
    val save = {
        val pair = SyncPair(pairName.trim(), local, remote.trim('/'), interval.toInt(), hidden,
            ignore.split(',').map { it.trim() }.filter { it.isNotEmpty() }, existing?.paused ?: false)
        Hub.savePair(existing?.name, pair)
        onDone(pair.name)
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (existing == null) "Add a folder" else "Edit ${existing.name}") },
            navigationIcon = { IconButton(onClick = back) { Sym(R.drawable.sym_arrow_back, "Back") } })
    }) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle("What to sync", Modifier.padding(top = 0.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Choice(R.drawable.sym_folder_fill1, "On this phone", local.ifEmpty { "Choose a folder" }.let(::shortPath),
                    segment(0, 2)) { pick.launch(null) }
                Choice(R.drawable.sym_cloud_fill1, "On the server", "/$remote", segment(1, 2)) { browsing = true }
            }
            SectionTitle("Details")
            OutlinedTextField(pairName, { pairName = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true,
                isError = pairName.isNotEmpty() && badName, shape = RoundedCornerShape(16.dp),
                supportingText = { if (taken) Text("Another folder has this name") })
            OutlinedTextField(interval, { interval = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
                label = { Text("Check the server every (seconds)") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                leadingIcon = { Sym(R.drawable.sym_schedule) },
                supportingText = { Text("Changes on this phone sync right away; this is for changes on the server. At least 30.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(ignore, { ignore = it }, Modifier.fillMaxWidth(), label = { Text("Leave out") },
                placeholder = { Text("*.tmp, node_modules") }, shape = RoundedCornerShape(16.dp),
                leadingIcon = { Sym(R.drawable.sym_block) },
                supportingText = { Text("Patterns separated by commas; * and ? match any text and any character") })
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                ListItem(
                    headlineContent = { Text("Hidden files") },
                    supportingContent = { Text("Sync files and folders whose name starts with a dot") },
                    leadingContent = { Sym(R.drawable.sym_visibility_off) },
                    trailingContent = { Switch(hidden, { hidden = it }) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                )
            }
            Button(onClick = save, enabled = valid, modifier = Modifier.fillMaxWidth().height(56.dp).padding(top = 4.dp),
                shape = RoundedCornerShape(28.dp), contentPadding = ButtonDefaults.MediumContentPadding) {
                Sym(R.drawable.sym_check_circle, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (existing == null) "Start syncing" else "Save", style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(24.dp))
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Choice(icon: Int, title: String, value: String, shape: androidx.compose.ui.graphics.Shape, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().clickable(onClick = onClick), shape = shape, color = c.surfaceContainer) {
        ListItem(
            headlineContent = { Text(value, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            overlineContent = { Text(title) },
            leadingContent = { Badge(icon, c.primaryContainer, c.onPrimaryContainer, MaterialShapes.Square.toShape(), 44.dp, 24.dp) },
            trailingContent = { Text("Choose", color = c.primary, style = MaterialTheme.typography.labelLarge) },
            colors = ListItemDefaults.colors(containerColor = c.surfaceContainer),
        )
    }
}

/** Walks the server's folders, starting from the account's root. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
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
    val c = MaterialTheme.colorScheme
    AlertDialog(onDismissRequest = onDismiss,
        icon = { Sym(R.drawable.sym_cloud) },
        title = { Text(if (path.isEmpty()) "Your files" else path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                if (path.isNotEmpty()) {
                    ListItem(headlineContent = { Text("Back to /${path.substringBeforeLast('/', "")}") },
                        leadingContent = { Sym(R.drawable.sym_arrow_back) },
                        colors = ListItemDefaults.colors(containerColor = c.surfaceContainerHigh),
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { path = path.substringBeforeLast('/', "") })
                }
                when {
                    error.isNotEmpty() -> Text(error, Modifier.padding(16.dp), color = c.error)
                    folders == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    folders!!.isEmpty() -> Text("No folders inside.", Modifier.padding(16.dp), color = c.onSurfaceVariant)
                    else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(folders!!.size) { index ->
                            val folder = folders!![index]
                            ListItem(headlineContent = { Text(folder.substringAfterLast('/')) },
                                leadingContent = { Sym(R.drawable.sym_folder_fill1, tint = c.primary) },
                                trailingContent = { Sym(R.drawable.sym_chevron_right) },
                                colors = ListItemDefaults.colors(containerColor = c.surfaceContainerHigh),
                                modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { path = folder })
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(path) }) { Text("Use /$path") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
