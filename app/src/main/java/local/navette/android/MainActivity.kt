package local.navette.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import local.escale.theme.EscaleTheme

class MainActivity : ComponentActivity() {
    /** The pair Escale asked to see; read once by the UI. */
    private val asked = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Hub.init(this)
        SyncService.start(this)
        if (savedInstanceState == null) openAsked(intent)
        setContent { EscaleTheme { App(asked) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openAsked(intent)
    }

    private fun openAsked(intent: Intent?) {
        if (intent?.action == ACTION_PAIR) asked.value = intent.getStringExtra("name")
    }

    companion object {
        /** Escale's: opens the folder pair called `name`. */
        const val ACTION_PAIR = "local.navette.action.PAIR"
    }
}

/** The screens, as a small back stack: home, a pair, the pair editor, the account. */
sealed interface Screen {
    data object Home : Screen
    data class Pair(val name: String) : Screen
    data class Edit(val name: String?) : Screen
    data object Account : Screen
}

private val ScreenSaver = listSaver<List<Screen>, String>(
    save = { stack ->
        stack.map {
            when (it) {
                Screen.Home -> "home"
                is Screen.Pair -> "pair:${it.name}"
                is Screen.Edit -> "edit:${it.name ?: ""}"
                Screen.Account -> "account"
            }
        }
    },
    restore = { saved ->
        saved.map {
            when {
                it.startsWith("pair:") -> Screen.Pair(it.removePrefix("pair:"))
                it.startsWith("edit:") -> Screen.Edit(it.removePrefix("edit:").ifEmpty { null })
                it == "account" -> Screen.Account
                else -> Screen.Home
            }
        }
    },
)

@Composable
fun App(asked: MutableState<String?>) {
    val config by Hub.config.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var stack by rememberSaveable(stateSaver = ScreenSaver) { mutableStateOf(listOf<Screen>(Screen.Home)) }
    val go: (Screen) -> Unit = { stack = stack + it }
    val back: () -> Unit = { if (stack.size > 1) stack = stack.dropLast(1) }
    BackHandler(enabled = stack.size > 1, onBack = back)
    LaunchedEffect(asked.value) {
        val name = asked.value ?: return@LaunchedEffect
        asked.value = null
        if (config.pairs.any { it.name == name }) stack = listOf(Screen.Home, Screen.Pair(name))
    }

    if (config.account == null) {
        AccountScreen(first = true, onDone = { SyncService.start(context) }, onBack = null)
        return
    }
    when (val screen = stack.last()) {
        Screen.Home -> HomeScreen(go)
        is Screen.Pair -> PairScreen(screen.name, go, back)
        // After saving, a renamed pair's screen would point at the old name: go home instead.
        is Screen.Edit -> EditScreen(screen.name, onDone = { saved ->
            stack = stack.dropLast(1).filter { it !is Screen.Pair || it.name == saved }
        }, back)
        Screen.Account -> AccountScreen(first = false, onDone = back, onBack = back)
    }
}

/** What the phone must allow for Navette to work like the desktop app. */
object Permissions {
    fun files() = Environment.isExternalStorageManager()

    fun battery(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun notifications(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun filesIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))

    @SuppressLint("BatteryLife") // a sync app that reacts to every change is the accepted case
    fun batteryIntent(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
}
