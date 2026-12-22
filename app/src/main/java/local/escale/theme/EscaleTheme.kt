package local.escale.theme

// The same file in every app of the family; the reference copy is client/EscaleTheme.kt in
// Escale's core/theme-contract. Change every copy together (the contract: docs/theme-contract.md).

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.json.JSONException
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * The launcher's palette and roundness, or the device's own colours and Material's corners when
 * Escale is not installed. The last known theme is kept, so an app never waits for the launcher.
 */
object EscaleTheme {
    private data class Theme(val corner: Int, val light: Map<String, Int>, val dark: Map<String, Int>)

    private var theme by mutableStateOf<Theme?>(null)
    @Volatile private var loaded = false
    private val refreshing = Any()

    /** Escale's corner size, 0 for square; null without Escale. */
    val corner: Dp? get() = theme?.corner?.dp

    /** [size] as this app draws it by default, scaled by Escale's roundness (12 changes nothing). */
    fun scaled(size: Dp): Dp {
        val corner = theme?.corner ?: return size
        return (size * (corner / 12f)).coerceAtMost(maxOf(size, 36.dp))
    }

    /** Reads the kept theme. Cheap, and only the first call does anything. */
    fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            theme = try {
                prefs(context).getString("theme", null)?.let { fromJson(JSONObject(it)) }
            } catch (e: JSONException) {
                null
            }
            loaded = true
        }
    }

    /** Asks Escale for its theme and keeps it. Not for the main thread: the launcher may have to start. */
    fun refresh(context: Context) {
        load(context)
        // A lock of its own: load() runs on the main thread and must never wait for the launcher.
        synchronized(refreshing) { ask(context) }
    }

    private fun ask(context: Context) {
        val debug = context.packageName.endsWith(".debug")
        val escale = if (debug) "local.escale.android.debug" else "local.escale.android"
        val provider = context.packageManager.resolveContentProvider("$escale.theme", 0)
        if (provider?.packageName != escale) {
            keep(context, null)
            return
        }
        try {
            val answer = context.contentResolver.call("$escale.theme", "theme", null, null) ?: return
            if (answer.getInt("version") != 1) return
            keep(context, Theme(answer.getInt("corner", 12).coerceIn(0, 64), colors(answer, "light"), colors(answer, "dark")))
        } catch (e: Exception) {
            Log.w("EscaleTheme", "Escale did not answer, keeping the last theme", e)
        }
    }

    private fun keep(context: Context, new: Theme?) {
        if (new == theme) return
        theme = new
        prefs(context).edit().putString("theme", new?.let { toJson(it).toString() }).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("escale_theme", Context.MODE_PRIVATE)

    private fun colors(answer: Bundle, key: String): Map<String, Int> {
        val bundle = answer.getBundle(key) ?: return emptyMap()
        return bundle.keySet().associateWith { bundle.getInt(it) }
    }

    private fun toJson(theme: Theme) = JSONObject()
        .put("corner", theme.corner)
        .put("light", JSONObject(theme.light))
        .put("dark", JSONObject(theme.dark))

    private fun fromJson(json: JSONObject): Theme {
        fun colors(key: String) = json.getJSONObject(key).let { roles -> roles.keys().asSequence().associateWith { roles.getInt(it) } }
        return Theme(json.getInt("corner"), colors("light"), colors("dark"))
    }

    /** The colours to draw with. A role Escale does not send keeps the device's colour. */
    fun colorScheme(context: Context, dark: Boolean): ColorScheme {
        val device = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        val roles = theme?.let { if (dark) it.dark else it.light } ?: return device
        return device.with(roles)
    }

    private fun ColorScheme.with(roles: Map<String, Int>): ColorScheme {
        fun c(role: String, device: Color) = roles[role]?.let { Color(it) } ?: device
        return copy(
            primary = c("primary", primary),
            onPrimary = c("onPrimary", onPrimary),
            primaryContainer = c("primaryContainer", primaryContainer),
            onPrimaryContainer = c("onPrimaryContainer", onPrimaryContainer),
            secondary = c("secondary", secondary),
            onSecondary = c("onSecondary", onSecondary),
            secondaryContainer = c("secondaryContainer", secondaryContainer),
            onSecondaryContainer = c("onSecondaryContainer", onSecondaryContainer),
            tertiary = c("tertiary", tertiary),
            onTertiary = c("onTertiary", onTertiary),
            tertiaryContainer = c("tertiaryContainer", tertiaryContainer),
            onTertiaryContainer = c("onTertiaryContainer", onTertiaryContainer),
            error = c("error", error),
            onError = c("onError", onError),
            errorContainer = c("errorContainer", errorContainer),
            onErrorContainer = c("onErrorContainer", onErrorContainer),
            surface = c("surface", surface),
            onSurface = c("onSurface", onSurface),
            onSurfaceVariant = c("onSurfaceVariant", onSurfaceVariant),
            outline = c("outline", outline),
            outlineVariant = c("outlineVariant", outlineVariant),
            inverseSurface = c("inverseSurface", inverseSurface),
            inverseOnSurface = c("inverseOnSurface", inverseOnSurface),
            inversePrimary = c("inversePrimary", inversePrimary),
            surfaceDim = c("surfaceDim", surfaceDim),
            surfaceBright = c("surfaceBright", surfaceBright),
            surfaceContainerLowest = c("surfaceContainerLowest", surfaceContainerLowest),
            surfaceContainerLow = c("surfaceContainerLow", surfaceContainerLow),
            surfaceContainer = c("surfaceContainer", surfaceContainer),
            surfaceContainerHigh = c("surfaceContainerHigh", surfaceContainerHigh),
            surfaceContainerHighest = c("surfaceContainerHighest", surfaceContainerHighest),
            background = c("background", background),
            onBackground = c("onBackground", onBackground),
            surfaceTint = c("surfaceTint", surfaceTint),
            scrim = c("scrim", scrim),
            surfaceVariant = c("surfaceVariant", surfaceVariant),
        )
    }

    /** Material's shape scale, built on Escale's corner the way the launcher builds its own. */
    internal fun shapes(): Shapes {
        val corner = theme?.corner ?: return Shapes()
        fun shape(thirds: Int) = RoundedCornerShape((corner * thirds / 3f).dp)
        return Shapes(
            extraSmall = shape(1), small = shape(2), medium = shape(3), large = shape(4),
            largeIncreased = shape(5), extraLarge = shape(7), extraLargeIncreased = shape(8), extraExtraLarge = shape(12),
        )
    }
}

/** A rounded shape of [size], following Escale's roundness. */
fun rounded(size: Dp) = RoundedCornerShape(EscaleTheme.scaled(size))

/** Material 3 Expressive with Escale's palette and corners, light or dark with the system. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun EscaleTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    EscaleTheme.load(context)
    // Broadcasts can be missed (a stopped app gets none), so ask again whenever the app comes back.
    LifecycleResumeEffect(Unit) {
        val app = context.applicationContext
        thread { EscaleTheme.refresh(app) }
        onPauseOrDispose {}
    }
    MaterialExpressiveTheme(
        colorScheme = EscaleTheme.colorScheme(context, isSystemInDarkTheme()),
        motionScheme = MotionScheme.expressive(),
        shapes = EscaleTheme.shapes(),
        content = content,
    )
}

/** Escale's `local.escale.THEME_CHANGED`. The intent only prompts a fresh read, so its sender does not matter. */
open class EscaleThemeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        thread {
            try {
                EscaleTheme.refresh(context.applicationContext)
                changed(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }

    /** For what lives outside the app's own window, such as a home-screen widget. */
    protected open fun changed(context: Context) = Unit
}
